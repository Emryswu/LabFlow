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

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.audit.OperationLog;
import com.arthur.labops.audit.OperationLogRepository;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationPaymentTimeoutService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.expiry.RabbitExpiryTopologyProperties;
import com.arthur.labops.reservation.expiry.RabbitReservationExpiryListener;
import com.arthur.labops.reservation.expiry.ReservationCompletionService;
import com.arthur.labops.reservation.expiry.ReservationDeadlineHandler;
import com.arthur.labops.reservation.expiry.ReservationExpirationService;
import com.arthur.labops.reservation.expiry.ReservationExpiryCompensationJob;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 延迟队列补偿与 {@code expireIfPending} 之间的竞争。
 *
 * <p>CI 默认配置（H2 + 本地锁 + 本地调度器）下，这些测试直接调用
 * {@link ReservationExpiryCompensationJob}、{@link ReservationExpirationService}，
 * 以及手动构造的 {@link RabbitReservationExpiryListener}。它们不等待
 * {@code TaskScheduler}，也不需要 broker。
 *
 * <p>真实 Rabbit 的队首阻塞顺序测试放在
 * {@link com.arthur.labops.reservation.expiry.RabbitReservationExpiryOrderingIntegrationTest}，
 * {@code 127.0.0.1:5672} 没开时会跳过。补偿的加锁顺序 {@code Equipment → Reservation}
 * 由 {@link ReservationLockOrderIntegrationTest} 负责。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ReservationExpiryConcurrencyTest {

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
    private OperationLogRepository operationLogRepository;

    @Autowired
    private ReservationExpirationService expirationService;

    @Autowired
    private ReservationPaymentTimeoutService paymentTimeoutService;

    @Autowired
    private ReservationDeadlineHandler deadlineHandler;

    @Autowired
    private ReservationExpiryCompensationJob compensationJob;

    @Autowired
    private EquipmentStatusService equipmentStatusService;


    @Autowired

    private ReservationCompletionService completionService;

    @Autowired
    private AuditLogService auditLogService;

    /**
     * 不变式：补偿只让逾期的 PENDING 行过期；{@code expiresAt} 已过时的 APPROVED 行和
     * 尚未到期的 PENDING 行保持不变。扫描两次是幂等的。失败表现：{@code expireIfPending}
     * 不看状态，或 {@code findOverduePendingIds} 丢掉了 {@code expiresAt <= now}。
     */
    @Test
    void compensationExpiresOnlyOverduePendingRowsAndIsIdempotent() {
        Reservation overduePendingRow = overduePending("job-pending");
        Reservation futurePendingRow = futurePending("job-future");
        Reservation approvedStaleExpiry = terminalWithPastExpiry("job-approved", Reservation::approve);

        compensationJob.expireOverduePendingReservations();
        compensationJob.expireOverduePendingReservations();

        assertThat(reservationRepository.findById(overduePendingRow.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(reservationRepository.findById(futurePendingRow.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PENDING);
        assertThat(reservationRepository.findById(approvedStaleExpiry.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.APPROVED);
    }

    /**
     * 不变式：迟到的延迟消息（Rabbit 监听器 / 本地调度器 / 补偿）不能让 APPROVED、
     * CANCELLED 或 COMPLETED 过期。
     * 失败表现：{@code expireIfPending} 只检查 {@code expiresAt}。
     */
    @Test
    void staleExpiryDoesNotRevertApprovedCancelledOrCompleted() {
        Reservation approved = terminalWithPastExpiry("stale-approved", Reservation::approve);
        Reservation cancelled = terminalWithPastExpiry("stale-cancelled", Reservation::cancel);
        Reservation completed = terminalWithPastExpiry("stale-completed", reservation -> {
            reservation.approve();
            reservation.complete();
        });

        assertThat(expirationService.expireIfPending(approved.getId())).isFalse();
        assertThat(expirationService.expireIfPending(cancelled.getId())).isFalse();
        assertThat(expirationService.expireIfPending(completed.getId())).isFalse();
        assertThat(reservationRepository.findById(approved.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.APPROVED);
        assertThat(reservationRepository.findById(cancelled.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED);
        assertThat(reservationRepository.findById(completed.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.COMPLETED);
    }

    /**
     * 不变式：Rabbit 重复消费同一个逾期 id，只过期一次，只写一行系统审计。在这里手动
     * 构造监听器，这样默认 CI（本地过期模式）也能覆盖消费路径。
     */
    @Test
    void rabbitListenerDuplicateConsumeExpiresOnce() {
        Reservation overdue = overduePending("listener-dup");
        long auditsBefore = expiryAudits(overdue.getId());
        RabbitReservationExpiryListener listener = new RabbitReservationExpiryListener(
                deadlineHandler, new RabbitExpiryTopologyProperties());

        listener.expire(String.valueOf(overdue.getId()));
        listener.expire(String.valueOf(overdue.getId()));

        assertThat(reservationRepository.findById(overdue.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(expiryAudits(overdue.getId()) - auditsBefore).isEqualTo(1);
    }

    /**
     * 不变式：对同一个逾期 PENDING 的两次并发过期尝试，只写一次 EXPIRED，只产生一行系统审计。
     * 触发方式：屏障之后两个 {@code REQUIRES_NEW} 的 {@code expireIfPending} 调用。
     * 失败表现：缺少行锁让两边都看到 PENDING，或者 expire 返回 false 时也记了审计。
     */
    @Test
    void concurrentExpireIfPendingIsIdempotentAndAuditsOnce() throws Exception {
        Reservation overdue = overduePending("double-expire");
        long auditsBefore = expiryAudits(overdue.getId());
        CyclicBarrier start = new CyclicBarrier(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = executor.submit(() -> {
                start.await();
                return expirationService.expireIfPending(overdue.getId());
            });
            Future<Boolean> second = executor.submit(() -> {
                start.await();
                return expirationService.expireIfPending(overdue.getId());
            });
            assertThat(List.of(
                    getOrTimeout(first, "expire first"),
                    getOrTimeout(second, "expire second")))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            shutdownRace(executor);
        }

        assertThat(reservationRepository.findById(overdue.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(expiryAudits(overdue.getId()) - auditsBefore).isEqualTo(1);
    }

    /**
     * 不变式：逾期的 PENDING 永远不会被 APPROVED；老师审批和补偿都认定为 EXPIRED（HTTP 409）。
     */
    @Test
    void concurrentApproveAndExpireOnOverdueNeverLeaveApproved() throws Exception {
        Reservation overdue = overduePending("approve-vs-expire");
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        CyclicBarrier start = new CyclicBarrier(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> decision = executor.submit(() -> {
                start.await();
                return mockMvc.perform(patch("/api/reservations/{id}/decision", overdue.getId())
                                .header(HttpHeaders.AUTHORIZATION, teacher)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"decision\":\"APPROVED\"}"))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Boolean> expired = executor.submit(() -> {
                start.await();
                return expirationService.expireIfPending(overdue.getId());
            });
            int http = getOrTimeout(decision, "approve vs expire");
            getOrTimeout(expired, "approve vs expire");
            assertThat(http).isEqualTo(409);
        } finally {
            shutdownRace(executor);
        }

        assertThat(reservationRepository.findById(overdue.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
    }

    /**
     * 不变式：对逾期 PENDING 的取消和过期竞争，结果是 CANCELLED 或 EXPIRED，永远不会是
     * PENDING，而且两个写入方不能都成功。
     */
    @Test
    void concurrentCancelAndExpireLeaveSingleTerminalStatus() throws Exception {
        Reservation overdue = overduePending("cancel-vs-expire");
        String student = bearer(mockMvc, objectMapper, "student", "student123");
        CyclicBarrier start = new CyclicBarrier(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> cancel = executor.submit(() -> {
                start.await();
                return mockMvc.perform(patch("/api/reservations/{id}/cancel", overdue.getId())
                                .header(HttpHeaders.AUTHORIZATION, student))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Boolean> expire = executor.submit(() -> {
                start.await();
                return expirationService.expireIfPending(overdue.getId());
            });
            int cancelStatus = getOrTimeout(cancel, "cancel vs expire");
            boolean didExpire = getOrTimeout(expire, "cancel vs expire");
            assertThat(cancelStatus == 200 || didExpire).isTrue();
            assertThat(cancelStatus == 200 && didExpire).isFalse();
        } finally {
            shutdownRace(executor);
        }

        assertThat(reservationRepository.findById(overdue.getId()).orElseThrow().getStatus())
                .isIn(ReservationStatus.CANCELLED, ReservationStatus.EXPIRED);
    }

    /**
     * 不变式：一次 {@code expireIfPending} 失败不能挡住后面的 id。每个 id 都是
     * {@code REQUIRES_NEW}；任务按行捕获异常。
     * 失败表现：未捕获的异常中断了扫描循环。
     */
    @Test
    void compensationContinuesAfterOneReservationFails() {
        Reservation first = overduePending("batch-ok-1");
        Reservation boom = overduePending("batch-boom");
        Reservation third = overduePending("batch-ok-2");

        ReservationExpirationService wrapping = new ReservationExpirationService(
                reservationRepository, equipmentRepository, equipmentStatusService, auditLogService) {
            @Override
            public boolean expireIfPending(Long reservationId) {
                if (reservationId.equals(boom.getId())) {
                    throw new IllegalStateException("simulated expire failure");
                }
                return expirationService.expireIfPending(reservationId);
            }
        };
        new ReservationExpiryCompensationJob(reservationRepository, wrapping, paymentTimeoutService,
                completionService, equipmentRepository, equipmentStatusService, 500)
                .expireOverduePendingReservations();

        assertThat(reservationRepository.findById(first.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(reservationRepository.findById(boom.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PENDING);
        assertThat(reservationRepository.findById(third.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
    }

    /**
     * 不变式：EXPIRED 不是冲突状态，所以这个时间窗口可以再被预约。
     */
    @Test
    void expiredSlotCanBeBookedAgain() throws Exception {
        Equipment equipment = equipmentRepository.saveAndFlush(new Equipment(
                "EX-" + UUID.randomUUID().toString().substring(0, 8),
                "过期并发-reuse-slot",
                "并发测试",
                "实验楼 E101"));
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        Instant start = Instant.now().plus(4, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant end = start.plus(1, ChronoUnit.HOURS);
        Reservation overdue = reservationRepository.saveAndFlush(new Reservation(
                equipment,
                student.getId(),
                student.getDisplayName(),
                "reuse-slot",
                start,
                end,
                Instant.now().minusSeconds(5)));

        assertThat(expirationService.expireIfPending(overdue.getId())).isTrue();

        mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "equipmentId", equipment.getId(),
                                "purpose", "过期后重订",
                                "startTime", start.toString(),
                                "endTime", end.toString()))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    /**
     * 不变式：针对不存在的行的延迟消息是空操作，监听器不会让这次消费失败。
     */
    @Test
    void expireIfPendingUnknownIdReturnsFalse() {
        assertThat(expirationService.expireIfPending(Long.MAX_VALUE)).isFalse();
    }

    private Reservation overduePending(String label) {
        return saveReservation(label, Instant.now().minusSeconds(5));
    }

    private Reservation futurePending(String label) {
        return saveReservation(label, Instant.now().plus(15, ChronoUnit.MINUTES));
    }

    private Reservation terminalWithPastExpiry(String label, java.util.function.Consumer<Reservation> mutation) {
        Reservation reservation = saveReservation(label, Instant.now().minusSeconds(5));
        mutation.accept(reservation);
        return reservationRepository.saveAndFlush(reservation);
    }

    private Reservation saveReservation(String label, Instant expiresAt) {
        Equipment equipment = equipmentRepository.saveAndFlush(new Equipment(
                "EX-" + UUID.randomUUID().toString().substring(0, 8),
                "过期并发-" + label,
                "并发测试",
                "实验楼 E101"));
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        Instant start = Instant.now().plus(4, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        return reservationRepository.saveAndFlush(new Reservation(
                equipment,
                student.getId(),
                student.getDisplayName(),
                label,
                start,
                start.plus(1, ChronoUnit.HOURS),
                expiresAt));
    }

    private long expiryAudits(Long reservationId) {
        return operationLogRepository.findAll().stream()
                .filter(log -> "RESERVATION_EXPIRED".equals(log.getAction()))
                .filter(log -> reservationId.equals(log.getTargetId()))
                .map(OperationLog::getId)
                .count();
    }

    private static <T> T getOrTimeout(Future<T> future, String race) throws Exception {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            throw new AssertionError("timeout (" + race + ")", timeout);
        }
    }

    private static void shutdownRace(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
            throw new AssertionError("worker threads did not terminate; possible database deadlock");
        }
    }
}
