package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import jakarta.persistence.OptimisticLockException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 现有顺序执行的 API 测试没覆盖到的预约状态机竞争。
 *
 * <p>CI（GitHub Actions 上的 {@code ./mvnw verify}）：默认 profile 是 H2 + 本地锁 + 本地过期。
 * 这个类的所有测试都在 CI 上运行。审批、取消、完成之间的竞争以前需要 MySQL 的
 * {@code FOR UPDATE}，现在 {@code Reservation.version} 不靠行锁也能在 H2 上让丢失更新
 * 失败。悲观锁没有变，仍是 MySQL 上的主要保证。互补的 HTTP 请求对（重复批准、完成
 * vs 取消）仍通过 MockMvc 断言 200+409。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ReservationStateMachineConcurrencyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EquipmentRepository equipmentRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private PlatformUserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    /**
     * 不变式：看到同一个 {@code Reservation.version} 的两个写入方不能都提交；恰好一个修改胜出，
     * 另一个是乐观锁失败（经 {@code GlobalExceptionHandler} 转为 HTTP 409 {@code RESOURCE_BUSY}）。
     * 触发方式：两个 {@code REQUIRES_NEW} 事务各自 {@code findById}（不加
     * {@code PESSIMISTIC_WRITE}），{@link CyclicBarrier} 之后一个批准一个取消再 flush。
     * 故意不加悲观锁，这样走的就是 {@code @Version} 要防的 H2 丢失更新路径：HTTP 的审批和
     * 取消可能被串行化，而取消 APPROVED 是合法的第二个 200。
     * 失败表现：缺少 {@code @Version}（两边都提交），或异常没被转换成
     * {@code OptimisticLockingFailureException}。
     */
    @Test
    void concurrentApproveAndCancelLeaveExactlyOneTerminalStatus() throws Exception {
        Equipment equipment = newEquipment("approve-vs-cancel");
        Instant start = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = pending(equipment, start, start.plus(1, ChronoUnit.HOURS), "批准对取消").getId();
        CyclicBarrier loaded = new CyclicBarrier(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> approved = executor.submit(() ->
                    mutateSharedVersion(reservationId, loaded, Reservation::approve));
            Future<String> cancelled = executor.submit(() ->
                    mutateSharedVersion(reservationId, loaded, Reservation::cancel));

            List<String> outcomes = List.of(
                    getOrTimeout(approved, "approve vs cancel"),
                    getOrTimeout(cancelled, "approve vs cancel"));
            assertThat(outcomes).containsExactlyInAnyOrder("ok", "conflict");
        } finally {
            shutdownRace(executor);
        }

        ReservationStatus finalStatus = reservationRepository.findById(reservationId).orElseThrow().getStatus();
        assertThat(finalStatus).isIn(ReservationStatus.APPROVED, ReservationStatus.CANCELLED);
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getVersion()).isEqualTo(1L);
    }

    /**
     * 不变式：一个 PENDING 预约最多只能被批准一次。
     * 触发方式：管理员和老师同时对同一行 PATCH /decision APPROVED。
     * 失败表现：预约上缺少 {@code FOR UPDATE}，或者另一个事务提交后 {@code decide} 没有拒绝
     * 非 PENDING 状态。
     */
    @Test
    void concurrentDoubleApproveYieldsOneSuccessAndOneConflict() throws Exception {
        Long reservationId = createHttpReservation("double-approve");
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String admin = bearer(mockMvc, objectMapper, "admin", "admin123");
        CyclicBarrier start = new CyclicBarrier(2);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Integer> first = executor.submit(() -> {
                start.await();
                return decideStatus(reservationId, "APPROVED", teacher);
            });
            Future<Integer> second = executor.submit(() -> {
                start.await();
                return decideStatus(reservationId, "APPROVED", admin);
            });

            List<Integer> statuses = List.of(
                    first.get(10, TimeUnit.SECONDS),
                    second.get(10, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        }

        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.APPROVED);
    }

    /**
     * 不变式：重叠的 PENDING 行不能都变成 APPROVED。
     * 触发方式：插入两条重叠的 PENDING 行，然后两个老师在同一个屏障处批准它们。占用时段
     * 检查只看 APPROVED，所以恰好一个批准提交，另一个得到 409。
     */
    @Test
    void concurrentApproveOfOverlappingPendingLeavesSingleApproved() throws Exception {
        Equipment equipment = newEquipment("overlap-approve");
        Instant start = Instant.now().plus(6, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Reservation first = pending(equipment, start, start.plus(2, ChronoUnit.HOURS), "重叠审批A");
        Reservation second = pending(equipment, start.plus(30, ChronoUnit.MINUTES), start.plus(3, ChronoUnit.HOURS), "重叠审批B");
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String admin = bearer(mockMvc, objectMapper, "admin", "admin123");
        CyclicBarrier barrier = new CyclicBarrier(2);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Integer> left = executor.submit(() -> {
                barrier.await();
                return decideStatus(first.getId(), "APPROVED", teacher);
            });
            Future<Integer> right = executor.submit(() -> {
                barrier.await();
                return decideStatus(second.getId(), "APPROVED", admin);
            });

            List<Integer> statuses = List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
            assertThat(statuses.stream().filter(code -> code == 200).count()).isEqualTo(1);
            assertThat(statuses).contains(409);
        }

        List<ReservationStatus> stored = List.of(
                reservationRepository.findById(first.getId()).orElseThrow().getStatus(),
                reservationRepository.findById(second.getId()).orElseThrow().getStatus());
        assertThat(stored.stream().filter(status -> status == ReservationStatus.APPROVED).count())
                .isEqualTo(1);
        assertThat(stored).allMatch(status ->
                status == ReservationStatus.APPROVED || status == ReservationStatus.PENDING);
    }

    /**
     * 不变式：APPROVED 预约要么被完成，要么被取消，不会两者都发生。
     * 触发方式：老师 PATCH /complete，学生同时对同一个 APPROVED id PATCH /cancel。
     * 失败表现：缺少 {@code @Version}（H2 上两个 200）或跳过了状态校验。
     */
    @Test
    void concurrentCompleteAndCancelOnApprovedLeaveOneTerminalStatus() throws Exception {
        Long reservationId = createHttpReservation("complete-vs-cancel");
        mockMvc.perform(patch("/api/reservations/{id}/decision", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "teacher", "teacher123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\"}"))
                .andExpect(status().isOk());

        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String student = bearer(mockMvc, objectMapper, "student", "student123");
        CyclicBarrier start = new CyclicBarrier(2);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Integer> completed = executor.submit(() -> {
                start.await();
                return completeStatus(reservationId, teacher);
            });
            Future<Integer> cancelled = executor.submit(() -> {
                start.await();
                return cancelStatus(reservationId, student);
            });

            List<Integer> statuses = List.of(
                    completed.get(10, TimeUnit.SECONDS),
                    cancelled.get(10, TimeUnit.SECONDS));
            assertThat(statuses.stream().filter(code -> code == 200).count()).isEqualTo(1);
            assertThat(statuses).contains(409);
        }

        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isIn(ReservationStatus.COMPLETED, ReservationStatus.CANCELLED);
    }

    /**
     * 不变式：设备锁会把创建串行化，但不会给不相交的时间窗口凭空造出冲突。
     * 触发方式：两个学生请求（同一账号）在同一个屏障处 POST 不重叠的时间范围。
     * 失败表现：锁等待被映射成 409，或冲突查询用错了区间比较方式。
     */
    @Test
    void concurrentNonOverlappingCreatesOnSameEquipmentBothSucceed() throws Exception {
        Long equipmentId = createEquipment("disjoint");
        Instant morning = Instant.now().plus(8, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant afternoon = morning.plus(3, ChronoUnit.HOURS);
        String student = bearer(mockMvc, objectMapper, "student", "student123");
        CyclicBarrier start = new CyclicBarrier(2);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Integer> first = executor.submit(() -> {
                start.await();
                return createStatus(equipmentId, morning, morning.plus(1, ChronoUnit.HOURS), student);
            });
            Future<Integer> second = executor.submit(() -> {
                start.await();
                return createStatus(equipmentId, afternoon, afternoon.plus(1, ChronoUnit.HOURS), student);
            });

            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactly(201, 201);
        }
    }

    /**
     * 不变式：允许创建重叠的 PENDING；设备锁不能凭空造出冲突，也不能卡住。
     * 触发方式：同一个 CyclicBarrier 之后对同一个时间窗口发三次 POST。
     */
    @Test
    void threeConcurrentIdenticalCreatesAllStayPending() throws Exception {
        Long equipmentId = createEquipment("triple");
        Instant startTime = Instant.now().plus(9, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String body = reservationJson(equipmentId, startTime, startTime.plus(2, ChronoUnit.HOURS), "三路并发");
        String student = bearer(mockMvc, objectMapper, "student", "student123");
        CyclicBarrier start = new CyclicBarrier(3);

        try (ExecutorService executor = Executors.newFixedThreadPool(3)) {
            List<Future<Integer>> results = List.of(
                    executor.submit(() -> createRaw(body, student, start)),
                    executor.submit(() -> createRaw(body, student, start)),
                    executor.submit(() -> createRaw(body, student, start)));
            List<Integer> statuses = List.of(
                    results.get(0).get(10, TimeUnit.SECONDS),
                    results.get(1).get(10, TimeUnit.SECONDS),
                    results.get(2).get(10, TimeUnit.SECONDS));
            assertThat(statuses.stream().filter(code -> code == 201).count()).isEqualTo(3);
        }
    }

    /**
     * 不变式：REJECTED / EXPIRED / CANCELLED 不是冲突状态，所以时段可以再被预约。
     * COMPLETED/PENDING 不能被再次批准。
     * 触发方式：在一行上依次做合法和非法的状态流转，然后在空出来的时段上新建预约。
     * 失败表现：占用时段检查仍包含 REJECTED/EXPIRED/CANCELLED，或者
     * {@code decide}/{@code complete}/{@code cancel} 跳过了当前状态校验。
     */
    @Test
    void illegalTransitionsAreRejectedAndFreedSlotsAreReusable() throws Exception {
        Long equipmentId = createEquipment("transitions");
        Instant start = Instant.now().plus(10, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Long rejectedId = createHttpReservationOn(equipmentId, start, "将被拒绝");
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String student = bearer(mockMvc, objectMapper, "student", "student123");

        mockMvc.perform(patch("/api/reservations/{id}/complete", rejectedId)
                        .header(HttpHeaders.AUTHORIZATION, teacher))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_COMPLETABLE"));

        mockMvc.perform(patch("/api/reservations/{id}/decision", rejectedId)
                        .header(HttpHeaders.AUTHORIZATION, teacher)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REJECTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        mockMvc.perform(patch("/api/reservations/{id}/decision", rejectedId)
                        .header(HttpHeaders.AUTHORIZATION, teacher)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_PENDING"));

        mockMvc.perform(patch("/api/reservations/{id}/cancel", rejectedId)
                        .header(HttpHeaders.AUTHORIZATION, student))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_CANCELLABLE"));

        mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, student)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reservationJson(equipmentId, start, start.plus(1, ChronoUnit.HOURS), "拒绝后重订")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    private String mutateSharedVersion(Long reservationId, CyclicBarrier loaded,
                                       Consumer<Reservation> mutation) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        try {
            transaction.executeWithoutResult(status -> {
                Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
                try {
                    loaded.await(5, TimeUnit.SECONDS);
                } catch (Exception barrierError) {
                    throw new IllegalStateException("both writers must load the same version", barrierError);
                }
                mutation.accept(reservation);
                reservationRepository.flush();
            });
            return "ok";
        } catch (RuntimeException exception) {
            if (isOptimisticLock(exception)) {
                return "conflict";
            }
            throw exception;
        }
    }

    private static boolean isOptimisticLock(Throwable error) {
        while (error != null) {
            if (error instanceof OptimisticLockingFailureException
                    || error instanceof OptimisticLockException) {
                return true;
            }
            error = error.getCause();
        }
        return false;
    }

    private <T> T getOrTimeout(Future<T> future, String race) throws Exception {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new AssertionError("Deadlock or hang suspected (" + race + "): future did not complete in 10s.", timeout);
        }
    }

    private static void shutdownRace(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
            throw new AssertionError("worker threads did not terminate; possible database deadlock");
        }
    }

    private int decideStatus(Long reservationId, String decision, String bearer) throws Exception {
        return mockMvc.perform(patch("/api/reservations/{id}/decision", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"" + decision + "\"}"))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int cancelStatus(Long reservationId, String bearer) throws Exception {
        return mockMvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int completeStatus(Long reservationId, String bearer) throws Exception {
        return mockMvc.perform(patch("/api/reservations/{id}/complete", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int createStatus(Long equipmentId, Instant start, Instant end, String bearer) throws Exception {
        return createRaw(reservationJson(equipmentId, start, end, "非重叠并发"), bearer, null);
    }

    private int createRaw(String body, String bearer, CyclicBarrier start) throws Exception {
        if (start != null) {
            start.await();
        }
        return mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private Long createHttpReservation(String purpose) throws Exception {
        Long equipmentId = createEquipment(purpose);
        Instant start = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        return createHttpReservationOn(equipmentId, start, purpose);
    }

    private Long createHttpReservationOn(Long equipmentId, Instant start, String purpose) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reservationJson(equipmentId, start, start.plus(1, ChronoUnit.HOURS), purpose)))
                .andExpect(status().isCreated())
                .andReturn();
        return idFrom(result);
    }

    private Long createEquipment(String label) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", "SM-" + UUID.randomUUID().toString().substring(0, 8),
                                "name", "状态机测试-" + label,
                                "category", "并发测试",
                                "location", "实验楼 S101"))))
                .andExpect(status().isCreated())
                .andReturn();
        return idFrom(result);
    }

    private Equipment newEquipment(String label) {
        return equipmentRepository.saveAndFlush(new Equipment(
                "SM-" + UUID.randomUUID().toString().substring(0, 8),
                "状态机测试-" + label,
                "并发测试",
                "实验楼 S102"));
    }

    private Reservation pending(Equipment equipment, Instant start, Instant end, String purpose) {
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        return reservationRepository.saveAndFlush(new Reservation(
                equipment,
                student.getId(),
                student.getDisplayName(),
                purpose,
                start,
                end,
                Instant.now().plus(15, ChronoUnit.MINUTES)));
    }

    private String reservationJson(Long equipmentId, Instant start, Instant end, String purpose) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "equipmentId", equipmentId,
                "purpose", purpose,
                "startTime", start.toString(),
                "endTime", end.toString()));
    }

    private Long idFrom(MvcResult result) throws Exception {
        Map<String, Object> body = objectMapper.readValue(
                result.getResponse().getContentAsByteArray(), new TypeReference<>() {});
        return ((Number) body.get("id")).longValue();
    }
}
