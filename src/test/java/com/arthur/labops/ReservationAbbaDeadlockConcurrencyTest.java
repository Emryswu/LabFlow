package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 预约状态变更和创建工单之间真实发生的 ABBA 竞争。
 *
 * <p>两条路径都会锁 Equipment 和 Reservation。不变式是 {@code Equipment -> Reservation}
 * （多行预约按 {@code ORDER BY id}）。如果状态变更退回到 {@code Reservation -> Equipment}，
 * 或者批量查询丢掉了 {@code ORDER BY id}、同时另一个加锁方按不同顺序遍历 id，InnoDB
 * 就会死锁。{@code Future.get(10, SECONDS)} 把这种卡死变成测试失败。
 *
 * <p>H2 能验证的是：两个线程都返回、没有 500、（有 {@code @Version} 时）没有丢失更新。
 * H2 验证不了 MySQL 的死锁检测：它的锁管理器可能把顺序颠倒的情况也顺利跑完而不死锁。
 * 在 CI 的 H2 上通过，对 InnoDB 来说是必要不充分的；{@link TimeoutException} 仍然算
 * 硬失败。{@link ReservationLockOrderIntegrationTest} 里检查 SQL 顺序的测试仍是 CI 上稳定的
 * ORDER BY 检查。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ReservationAbbaDeadlockConcurrencyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * 不变式：同一台设备上的审批和故障报修都能完成，不能死锁。业务上的胜者要么是
     * APPROVED，要么是 CANCELLED（学生工单会取消自己未关闭的预约）。
     * 触发方式：用 CyclicBarrier 让老师 PATCH /decision APPROVED 和学生对同一设备/预约
     * POST /work-orders 同时发生。
     * 如果审批的加锁顺序退回到先 Reservation 后 Equipment，就会和工单的先 Equipment 后
     * Reservation 配对死锁（测试超时）。
     */
    @Test
    void concurrentApproveAndWorkOrderCreateDoNotDeadlock() throws Exception {
        Long equipmentId = createEquipment("abba-approve");
        Instant start = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = createReservation(equipmentId, start, "ABBA审批");
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String student = bearer(mockMvc, objectMapper, "student", "student123");
        CyclicBarrier barrier = new CyclicBarrier(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> approved = executor.submit(() -> {
                barrier.await();
                return decide(reservationId, teacher);
            });
            Future<Integer> reported = executor.submit(() -> {
                barrier.await();
                return createWorkOrder(equipmentId, student, "ABBA报修-审批");
            });

            int approveStatus = getOrTimeout(approved, "approve vs work-order");
            int workOrderStatus = getOrTimeout(reported, "approve vs work-order");
            assertThat(List.of(approveStatus, workOrderStatus)).allMatch(code -> code < 500);
            assertThat(approveStatus).isIn(200, 409);
            assertThat(workOrderStatus).isIn(201, 409);
        } finally {
            shutdownRace(executor);
        }
    }

    /**
     * 不变式：完成操作（先 Equipment，再一条 id 较大的预约）和有权限的工单（先 Equipment，
     * 再按 ORDER BY id 锁所有预约）都能结束。
     * 触发方式：一台设备上两条 APPROVED 记录；老师完成 id *较大* 的那条，同时管理员提交一张
     * 按升序批量锁住这两行的工单。
     * 如果去掉 {@code ORDER BY id}，且状态变更先锁较大的 id（或先锁预约再锁设备），
     * 两个加锁序列就可能成环，这个测试会超时。
     */
    @Test
    void concurrentCompleteOfHigherIdAndBatchWorkOrderDoNotDeadlock() throws Exception {
        Long equipmentId = createEquipment("abba-batch");
        Instant firstStart = Instant.now().plus(6, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Long lowerId = createReservation(equipmentId, firstStart, "低id预约");
        Long higherId = createReservation(equipmentId, firstStart.plus(3, ChronoUnit.HOURS), "高id预约");
        assertThat(higherId).isGreaterThan(lowerId);

        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String admin = bearer(mockMvc, objectMapper, "admin", "admin123");
        approve(lowerId, teacher);
        approve(higherId, teacher);

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> completed = executor.submit(() -> {
                barrier.await();
                return complete(higherId, teacher);
            });
            Future<Integer> reported = executor.submit(() -> {
                barrier.await();
                return createWorkOrder(equipmentId, admin, "ABBA报修-批量");
            });

            int completeStatus = getOrTimeout(completed, "complete higher-id vs batch work-order");
            int workOrderStatus = getOrTimeout(reported, "complete higher-id vs batch work-order");
            assertThat(List.of(completeStatus, workOrderStatus)).allMatch(code -> code < 500);
            assertThat(completeStatus).isIn(200, 409);
            assertThat(workOrderStatus).isIn(201, 409);
        } finally {
            shutdownRace(executor);
        }
    }

    /**
     * 不变式：取消较晚的那条预约，和另一个线程工单的批量加锁，在*业务*顺序上遍历 id 的
     * 方向相反（先大 id vs ORDER BY id），但*加锁*顺序相同（先 Equipment，再按升序锁预约）。
     * 触发方式：两条 PENDING 记录；学生取消 id 较大的那条，同时老师创建一张对这两行按
     * {@code ORDER BY id} 做 {@code FOR UPDATE} 的工单。
     * 如果批量查询丢掉了 {@code ORDER BY id} 并先拿到较大的 id，而取消仍先拿 Equipment
     * 再拿那个较大的 id，MySQL 就可能死锁。
     */
    @Test
    void concurrentCancelHigherIdAndWorkOrderBatchDoNotDeadlock() throws Exception {
        Long equipmentId = createEquipment("abba-cancel-batch");
        Instant firstStart = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Long lowerId = createReservation(equipmentId, firstStart, "低id待取消");
        Long higherId = createReservation(equipmentId, firstStart.plus(3, ChronoUnit.HOURS), "高id待取消");
        assertThat(higherId).isGreaterThan(lowerId);

        String student = bearer(mockMvc, objectMapper, "student", "student123");
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        CyclicBarrier barrier = new CyclicBarrier(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> cancelled = executor.submit(() -> {
                barrier.await();
                return cancel(higherId, student);
            });
            Future<Integer> reported = executor.submit(() -> {
                barrier.await();
                return createWorkOrder(equipmentId, teacher, "ABBA报修-高id取消");
            });

            int cancelStatus = getOrTimeout(cancelled, "cancel higher-id vs batch work-order");
            int workOrderStatus = getOrTimeout(reported, "cancel higher-id vs batch work-order");
            assertThat(List.of(cancelStatus, workOrderStatus)).allMatch(code -> code < 500);
            assertThat(cancelStatus).isIn(200, 409);
            assertThat(workOrderStatus).isIn(201, 409);
        } finally {
            shutdownRace(executor);
        }
    }

    private int getOrTimeout(Future<Integer> future, String race) throws Exception {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new AssertionError(
                    "Deadlock suspected (" + race + "): future did not complete in 10s. "
                            + "Likely Equipment/Reservation lock order was reverted to an ABBA cycle.",
                    timeout);
        }
    }

    private static void shutdownRace(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
            throw new AssertionError("worker threads did not terminate; possible database deadlock");
        }
    }

    private int decide(Long reservationId, String bearer) throws Exception {
        return mockMvc.perform(patch("/api/reservations/{id}/decision", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\"}"))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int complete(Long reservationId, String bearer) throws Exception {
        return mockMvc.perform(patch("/api/reservations/{id}/complete", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int cancel(Long reservationId, String bearer) throws Exception {
        return mockMvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, bearer))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int createWorkOrder(Long equipmentId, String bearer, String title) throws Exception {
        return mockMvc.perform(post("/api/work-orders")
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "equipmentId", equipmentId,
                                "title", title,
                                "description", "并发 ABBA 死锁探测，不依赖 sleep",
                                "priority", "HIGH"))))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private void approve(Long reservationId, String teacher) throws Exception {
        mockMvc.perform(patch("/api/reservations/{id}/decision", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, teacher)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\"}"))
                .andExpect(status().isOk());
    }

    private Long createEquipment(String label) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", "AB-" + UUID.randomUUID().toString().substring(0, 8),
                                "name", "ABBA测试-" + label,
                                "category", "并发测试",
                                "location", "实验楼 D101"))))
                .andExpect(status().isCreated())
                .andReturn();
        return idFrom(result);
    }

    private Long createReservation(Long equipmentId, Instant start, String purpose) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "equipmentId", equipmentId,
                                "purpose", purpose,
                                "startTime", start.toString(),
                                "endTime", start.plus(1, ChronoUnit.HOURS).toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        return idFrom(result);
    }

    private Long idFrom(MvcResult result) throws Exception {
        Map<String, Object> body = objectMapper.readValue(
                result.getResponse().getContentAsByteArray(), new TypeReference<>() {});
        return ((Number) body.get("id")).longValue();
    }
}
