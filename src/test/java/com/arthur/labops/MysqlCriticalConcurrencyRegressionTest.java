package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.payment.PaymentCallbackRequest;
import com.arthur.labops.payment.PaymentCallbackResult;
import com.arthur.labops.payment.PaymentCallbackService;
import com.arthur.labops.payment.PaymentIdempotency;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.PaymentTransactionType;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.expiry.ReservationCompletionService;
import com.arthur.labops.user.PlatformUserRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 只在 InnoDB REPEATABLE READ 下才出现的故障的回归覆盖。 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "labops.demo-users.enabled=true", "labops.demo-data.enabled=false",
        "labops.reservation-lock.mode=local", "labops.reservation-expiry.mode=local",
        "labops.reservation-expiry.scan-interval=3600000",
        "labops.payment.outbound.retry-interval=1h",
        "labops.payment.window=10m", "labops.payment.channel.callback-mode=IMMEDIATE",
        "labops.payment.channel.bill-directory=target/test-channel-bills/critical-mysql",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.rabbitmq.listener.direct.auto-startup=false",
        "management.health.redis.enabled=false", "management.health.rabbit.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.database-platform=org.hibernate.dialect.MySQLDialect",
        "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
        "spring.datasource.hikari.connection-init-sql=SET SESSION innodb_lock_wait_timeout=8"
})
@AutoConfigureMockMvc
@Import(MysqlCriticalConcurrencyRegressionTest.ControlledQueries.class)
@Timeout(90)
class MysqlCriticalConcurrencyRegressionTest {

    private static final long HOURLY_PRICE_CENTS = 6_000L;

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withPassword("critical_concurrency_test_password");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentCallbackService callbacks;
    @Autowired PaymentOrderRepository orders;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired ReservationRepository reservations;
    @Autowired QueryControl control;
    @Autowired ReservationCompletionService completionService;

    private PaymentScenario paymentScenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        paymentScenario = new PaymentScenario(mvc, mapper);
        control.jdbc = jdbc;
        assertThat(jdbc.queryForObject("select @@transaction_isolation", String.class))
                .isEqualTo("REPEATABLE-READ");
    }

    @Test
    void overlappingApprovalsSerializeOnEquipmentAndObserveTheLatestCommit() throws Exception {
        Long equipmentId = createFreeEquipment();
        Instant start = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String student = bearer(mvc, mapper, "student", "student123");
        String teacher = bearer(mvc, mapper, "teacher", "teacher123");
        Long firstId = createReservation(equipmentId, start, student);
        Long secondId = createReservation(equipmentId, start.plus(1, ChronoUnit.MINUTES), student);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Gate firstOwnsEquipment = new Gate("findByIdForUpdate", equipmentId, true);
        Gate secondHasOldSnapshot = new Gate("findEquipmentIdById", secondId, true);
        try {
            Future<DecisionResult> first = submit(pool, firstOwnsEquipment, () -> decide(firstId, teacher));
            reached(firstOwnsEquipment);

            // 这次普通的路由读故意在第一次审批还没提交时，为第二个事务建立一个旧的 RR 快照。
            Future<DecisionResult> second = submit(pool, secondHasOldSnapshot, () -> decide(secondId, teacher));
            reached(secondHasOldSnapshot);
            secondHasOldSnapshot.release.countDown();
            assertLockWait(secondHasOldSnapshot, second);

            firstOwnsEquipment.release.countDown();
            List<DecisionResult> results = List.of(
                    first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertThat(results).extracting(DecisionResult::httpStatus).containsExactly(200, 409);
            assertThat(results.get(1).code()).isEqualTo("RESERVATION_CONFLICT");
        } finally {
            // 每次暂停都有上限，但在这里把两道闸门都打开，也能防止断言失败时卡住数据库工作线程。
            firstOwnsEquipment.release.countDown();
            secondHasOldSnapshot.release.countDown();
            stop(pool);
        }

        assertThat(jdbc.queryForObject(
                "select count(*) from equipment_reservations where equipment_id=? and status='APPROVED'",
                Long.class, equipmentId)).isEqualTo(1L);
    }

    @Test
    void autoCompletionSeesAReservationApprovedWhileItWaitedForTheEquipment() throws Exception {
        Long equipmentId = createFreeEquipment();
        Long studentId = jdbc.queryForObject("select id from platform_users where username='student'", Long.class);
        Instant now = Instant.now();
        Long endedId = insertReservation(equipmentId, studentId, now.minus(3, ChronoUnit.HOURS),
                now.minus(2, ChronoUnit.HOURS), "APPROVED", now.minus(4, ChronoUnit.HOURS));
        // 已经开始、还在等老师审批：批准后设备立刻变为 IN_USE。
        Long startedId = insertReservation(equipmentId, studentId, now.minus(10, ChronoUnit.MINUTES),
                now.plus(50, ChronoUnit.MINUTES), "PENDING", now.plus(10, ChronoUnit.MINUTES));
        String teacher = bearer(mvc, mapper, "teacher", "teacher123");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Gate approvalOwnsEquipment = new Gate("findByIdForUpdate", equipmentId, true);
        Gate completionHasOldSnapshot = new Gate("findEquipmentIdById", endedId, true);
        try {
            Future<DecisionResult> approval = submit(pool, approvalOwnsEquipment, () -> decide(startedId, teacher));
            reached(approvalOwnsEquipment);

            // 路由读在审批还没提交时打开完成操作的快照，和定时扫描可能遇到的情况完全一样。
            Future<Boolean> completion = submit(pool, completionHasOldSnapshot,
                    () -> completionService.completeIfEnded(endedId, Instant.now()));
            reached(completionHasOldSnapshot);
            completionHasOldSnapshot.release.countDown();
            assertLockWait(completionHasOldSnapshot, completion);

            approvalOwnsEquipment.release.countDown();
            assertThat(approval.get(30, TimeUnit.SECONDS).httpStatus()).isEqualTo(200);
            assertThat(completion.get(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            approvalOwnsEquipment.release.countDown();
            completionHasOldSnapshot.release.countDown();
            stop(pool);
        }

        assertThat(jdbc.queryForObject("select status from equipment_reservations where id=?", String.class, endedId))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select status from equipment where id=?", String.class, equipmentId))
                .as("the reservation approved while completion waited is in progress, so the equipment is in use")
                .isEqualTo("IN_USE");
    }

    @Test
    void cancellationPreservesInUseStatusCommittedWhileWaitingForEquipmentLock() throws Exception {
        Long equipmentId = createFreeEquipment();
        String student = bearer(mvc, mapper, "student", "student123");
        String teacher = bearer(mvc, mapper, "teacher", "teacher123");
        Long cancelledId = createReservation(equipmentId, Instant.now().plus(7, ChronoUnit.DAYS), student);
        Long studentId = jdbc.queryForObject("select id from platform_users where username='student'", Long.class);
        Instant now = Instant.now();
        Long startedId = insertReservation(equipmentId, studentId, now.minus(10, ChronoUnit.MINUTES),
                now.plus(50, ChronoUnit.MINUTES), "PENDING", now.plus(10, ChronoUnit.MINUTES));

        whileWaitingForEquipment(equipmentId, "student",
                () -> assertThat(decide(startedId, teacher).httpStatus()).isEqualTo(200),
                () -> mvc.perform(patch("/api/reservations/{id}/cancel", cancelledId)
                                .header(HttpHeaders.AUTHORIZATION, student))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("CANCELLED")));

        assertThat(jdbc.queryForObject("select status from equipment where id=?", String.class, equipmentId))
                .isEqualTo("IN_USE");
    }

    @Test
    void manualCompletionPreservesMaintenanceCommittedWhileWaitingForEquipmentLock() throws Exception {
        Long equipmentId = createFreeEquipment();
        String teacher = bearer(mvc, mapper, "teacher", "teacher123");
        Long studentId = jdbc.queryForObject("select id from platform_users where username='student'", Long.class);
        Instant now = Instant.now();
        // 报修不会取消已结束的已确认预约，随后手动完成仍会运行状态同步。
        Long endedId = insertReservation(equipmentId, studentId, now.minus(3, ChronoUnit.HOURS),
                now.minus(2, ChronoUnit.HOURS), "APPROVED", now.minus(4, ChronoUnit.HOURS));
        String report = mapper.writeValueAsString(Map.of(
                "equipmentId", equipmentId, "title", "Maintenance while completing reservation",
                "description", "Teacher fault report immediately takes the equipment offline", "priority", "HIGH"));

        whileWaitingForEquipment(equipmentId, "teacher",
                () -> mvc.perform(post("/api/work-orders")
                                .header(HttpHeaders.AUTHORIZATION, teacher)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(report))
                        .andExpect(status().isCreated()),
                () -> mvc.perform(patch("/api/reservations/{id}/complete", endedId)
                                .header(HttpHeaders.AUTHORIZATION, teacher))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("COMPLETED")));

        assertThat(jdbc.queryForObject("select status from equipment where id=?", String.class, equipmentId))
                .isEqualTo("MAINTENANCE");
    }

    private void whileWaitingForEquipment(Long equipmentId, String waitingUser,
                                          CheckedAction firstAction, CheckedAction secondAction) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Gate firstOwnsEquipment = new Gate("findByIdForUpdate", equipmentId, true);
        Gate secondHasReadUser = new Gate("findByUsername", waitingUser, false);
        try {
            Future<?> first = submit(pool, firstOwnsEquipment, () -> {
                firstAction.run();
                return null;
            });
            reached(firstOwnsEquipment);

            Future<?> second = submit(pool, secondHasReadUser, () -> {
                secondAction.run();
                return null;
            });
            reached(secondHasReadUser);
            assertLockWait(secondHasReadUser, second);

            firstOwnsEquipment.release.countDown();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            firstOwnsEquipment.release.countDown();
            stop(pool);
        }
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }

    @Test
    void retirementSeesStudentFaultCommittedWhileWaitingForEquipmentLock() throws Exception {
        Long equipmentId = createFreeEquipment();
        String student = bearer(mvc, mapper, "student", "student123");
        String admin = bearer(mvc, mapper, "admin", "admin123");
        String report = mapper.writeValueAsString(Map.of(
                "equipmentId", equipmentId, "title", "MySQL fault report",
                "description", "Student report leaves the equipment available", "priority", "HIGH"));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Gate reportOwnsEquipment = new Gate("findByIdForUpdate", equipmentId, true);
        Gate retirementHasOldSnapshot = new Gate("findByUsername", "admin", false);
        try {
            Future<MvcResult> created = submit(pool, reportOwnsEquipment, () -> mvc.perform(post("/api/work-orders")
                            .header(HttpHeaders.AUTHORIZATION, student)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(report))
                    .andExpect(status().isCreated()).andReturn());
            reached(reportOwnsEquipment);

            Future<MvcResult> retirement = submit(pool, retirementHasOldSnapshot,
                    () -> mvc.perform(patch("/api/equipment/{id}/retire", equipmentId)
                                    .header(HttpHeaders.AUTHORIZATION, admin))
                            .andExpect(status().isConflict())
                            .andExpect(jsonPath("$.code").value("EQUIPMENT_HAS_OPEN_WORK_ORDERS"))
                            .andReturn());
            reached(retirementHasOldSnapshot);
            assertLockWait(retirementHasOldSnapshot, retirement);

            reportOwnsEquipment.release.countDown();
            created.get(30, TimeUnit.SECONDS);
            retirement.get(30, TimeUnit.SECONDS);
        } finally {
            reportOwnsEquipment.release.countDown();
            stop(pool);
        }

        assertThat(jdbc.queryForObject("select status from equipment where id=?", String.class, equipmentId))
                .isEqualTo("AVAILABLE");
    }

    @Test
    void secondFaultReportSeesWorkOrderCommittedWhileWaitingForEquipmentLock() throws Exception {
        Long equipmentId = createFreeEquipment();
        String student = bearer(mvc, mapper, "student", "student123");
        String report = mapper.writeValueAsString(Map.of(
                "equipmentId", equipmentId, "title", "Concurrent MySQL fault report",
                "description", "Both reports target the same available equipment", "priority", "HIGH"));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Gate firstOwnsEquipment = new Gate("findByIdForUpdate", equipmentId, true);
        Gate secondHasOldSnapshot = new Gate("findByUsername", "student", false);
        try {
            Future<MvcResult> first = submit(pool, firstOwnsEquipment, () -> mvc.perform(post("/api/work-orders")
                            .header(HttpHeaders.AUTHORIZATION, student)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(report))
                    .andExpect(status().isCreated()).andReturn());
            reached(firstOwnsEquipment);

            Future<MvcResult> second = submit(pool, secondHasOldSnapshot, () -> mvc.perform(post("/api/work-orders")
                            .header(HttpHeaders.AUTHORIZATION, student)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(report))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("ACTIVE_WORK_ORDER_EXISTS")).andReturn());
            reached(secondHasOldSnapshot);
            assertLockWait(secondHasOldSnapshot, second);

            firstOwnsEquipment.release.countDown();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            firstOwnsEquipment.release.countDown();
            stop(pool);
        }

        assertThat(jdbc.queryForObject(
                "select count(*) from fault_work_orders where equipment_id=? and category='FAULT'",
                Long.class, equipmentId)).isEqualTo(1L);
    }

    @Test
    void identicalSuccessfulCallbacksAreAllAcknowledgedAndFoldMoneyOnce() throws Exception {
        Long equipmentId = paymentScenario.createPricedEquipment("MYSQL-CB", HOURLY_PRICE_CENTS);
        Long reservationId = paymentScenario.createReservation(equipmentId, 1);
        paymentScenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);
        String idempotencyKey = PaymentIdempotency.payment(orderNo);
        PaymentCallbackRequest callback = new PaymentCallbackRequest(
                orderNo, idempotencyKey, PaymentTransactionType.PAYMENT,
                HOURLY_PRICE_CENTS, "MYSQL-DUP-" + reservationId,
                PaymentCallbackRequest.STATUS_SUCCESS, Instant.now());

        int deliveries = 10;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(deliveries);
        try {
            List<Future<PaymentCallbackResult>> attempts = new ArrayList<>();
            for (int index = 0; index < deliveries; index++) {
                attempts.add(pool.submit(() -> {
                    startGate.await();
                    return callbacks.handle(callback);
                }));
            }
            startGate.countDown();
            List<PaymentCallbackResult> results = getAll(attempts);
            assertThat(results).filteredOn(PaymentCallbackResult::accepted).hasSize(1);
            assertThat(results).allMatch(result -> result.orderStatus() == PaymentOrderStatus.PAID);
        } finally {
            stop(pool);
        }

        assertThat(transactions.countByOrderNo(orderNo)).isEqualTo(1L);
        assertThat(orders.findByOrderNo(orderNo).orElseThrow().getPaidCents())
                .isEqualTo(HOURLY_PRICE_CENTS);
        assertThat(reservations.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PAID);
    }

    @Test
    void firstCallbacksForDifferentOrdersNeitherDeadlockNorMisbill() throws Exception {
        // 同时测两种形态。各自设备上的订单不共享任何设备、预约或订单行，它们唯一会争用的
        // 结构是 payment_transactions 的幂等索引；同一台共享设备上的订单还会在同一个设备行
        // 后面排队。同订单测试这两种形态都没覆盖到，所以它们之间的加锁顺序颠倒会在那些
        // 测试里通过，只在这里暴露。
        List<Long> reservationIds = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            Long ownEquipment = paymentScenario.createPricedEquipment("MYSQL-XO-D", HOURLY_PRICE_CENTS);
            reservationIds.add(paymentScenario.createReservation(ownEquipment, 1));
        }
        Long sharedEquipment = paymentScenario.createPricedEquipment("MYSQL-XO-S", HOURLY_PRICE_CENTS);
        String student = bearer(mvc, mapper, "student", "student123");
        Instant slot = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        for (int index = 0; index < 4; index++) {
            // 间隔三小时、每个两小时：这些都必须走到 AWAITING_PAYMENT，所以它们是不同的可付款
            // 订单，而不是审批修复本该拒绝的重叠预约。
            reservationIds.add(createReservation(sharedEquipment, slot.plus(index * 3L, ChronoUnit.HOURS), student));
        }

        List<PaymentCallbackRequest> deliveries = new ArrayList<>();
        Map<String, Long> expectedCents = new java.util.LinkedHashMap<>();
        for (Long reservationId : reservationIds) {
            paymentScenario.approve(reservationId);
            String orderNo = PaymentService.orderNoFor(reservationId);
            // 两种形态的时长不同，所以按每个订单自己的金额扣款，而不是假设每小时价格一样。
            long amountCents = orders.findByOrderNo(orderNo).orElseThrow().getAmountCents();
            expectedCents.put(orderNo, amountCents);
            deliveries.add(new PaymentCallbackRequest(
                    orderNo, PaymentIdempotency.payment(orderNo), PaymentTransactionType.PAYMENT,
                    amountCents, "MYSQL-XO-" + reservationId,
                    PaymentCallbackRequest.STATUS_SUCCESS, Instant.now()));
        }

        LockCounters before = LockCounters.read();
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(deliveries.size());
        List<PaymentCallbackResult> results;
        try {
            List<Future<PaymentCallbackResult>> attempts = new ArrayList<>();
            for (PaymentCallbackRequest delivery : deliveries) {
                attempts.add(pool.submit(() -> {
                    startGate.await();
                    return callbacks.handle(delivery);
                }));
            }
            startGate.countDown();
            // 死锁在这里会表现为落败线程的异常，而不是悄悄算错，所以先收集结果再断言。
            results = getAll(attempts);
        } finally {
            stop(pool);
        }

        LockCounters after = LockCounters.read();
        assertThat(after.deadlocks() - before.deadlocks())
                .as("InnoDB deadlocks rolled back during concurrent first callbacks").isZero();
        assertThat(after.timeouts() - before.timeouts())
                .as("InnoDB lock wait timeouts during concurrent first callbacks").isZero();

        assertThat(results).as("one result per concurrent first callback").hasSize(8);
        assertThat(results).allMatch(PaymentCallbackResult::accepted);
        assertThat(results).allMatch(result -> result.orderStatus() == PaymentOrderStatus.PAID);

        for (Long reservationId : reservationIds) {
            String orderNo = PaymentService.orderNoFor(reservationId);
            assertThat(transactions.countByOrderNo(orderNo)).as("ledger rows for " + orderNo).isEqualTo(1L);
            assertThat(orders.findByOrderNo(orderNo).orElseThrow().getPaidCents())
                    .as("paid cents for " + orderNo).isEqualTo(expectedCents.get(orderNo));
            assertThat(reservations.findById(reservationId).orElseThrow().getStatus())
                    .as("status of reservation " + reservationId).isEqualTo(ReservationStatus.PAID);
        }
    }

    /**
     * InnoDB 会回滚死锁，落败方可能在看不到的地方被重试，所以“没有异常传到调用方”本身
     * 不能证明没发生死锁。这些引擎计数器才能证明。
     */
    private record LockCounters(long deadlocks, long timeouts) {
        static LockCounters read() throws Exception {
            // innodb_metrics 需要 PROCESS 权限，连接池里的应用用户没有；和上面锁等待探针一样
            // 借用 root。
            try (var connection = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
                return new LockCounters(
                        counter(connection, "lock_deadlocks"), counter(connection, "lock_timeouts"));
            }
        }

        private static long counter(java.sql.Connection connection, String metric) throws Exception {
            try (var statement = connection.prepareStatement(
                    "select `count`, status from information_schema.innodb_metrics where name=?")) {
                statement.setString(1, metric);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).as("innodb_metrics row for " + metric).isTrue();
                    // 宁可大声失败，也不要从一个 InnoDB 从没采样过的指标里读出恒定的零，那会让这个
                    // 探针无论回调做了什么都永远是绿的。
                    assertThat(rows.getString("status")).as("innodb_metrics " + metric).isEqualTo("enabled");
                    return rows.getLong("count");
                }
            }
        }
    }

    private Long createFreeEquipment() throws Exception {
        MvcResult result = mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mvc, mapper, "admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "code", "MYSQL-OV-" + UUID.randomUUID().toString().substring(0, 8),
                                "name", "MySQL overlapping approval",
                                "category", "concurrency",
                                "location", "test lab"))))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) read(result).get("id")).longValue();
    }

    private Long createReservation(Long equipmentId, Instant start, String authorization) throws Exception {
        MvcResult result = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "equipmentId", equipmentId,
                                "purpose", "MySQL overlap regression",
                                "startTime", start.toString(),
                                "endTime", start.plus(2, ChronoUnit.HOURS).toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) read(result).get("id")).longValue();
    }

    private Long insertReservation(Long equipmentId, Long requesterId, Instant start, Instant end,
                                   String status, Instant expiresAt) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    insert into equipment_reservations
                        (equipment_id, requester_id, requester_name, purpose,
                         start_time, end_time, status, created_at, expires_at, version)
                    values (?, ?, '学生', 'MySQL auto-completion regression', ?, ?, ?, ?, ?, 0)
                    """, java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, equipmentId);
            statement.setLong(2, requesterId);
            statement.setTimestamp(3, Timestamp.from(start));
            statement.setTimestamp(4, Timestamp.from(end));
            statement.setString(5, status);
            statement.setTimestamp(6, Timestamp.from(start.minus(1, ChronoUnit.DAYS)));
            statement.setTimestamp(7, Timestamp.from(expiresAt));
            return statement;
        }, key);
        return key.getKey().longValue();
    }

    private DecisionResult decide(Long reservationId, String authorization) throws Exception {
        MvcResult result = mvc.perform(patch("/api/reservations/{id}/decision", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\"}"))
                .andReturn();
        Map<String, Object> body = read(result);
        return new DecisionResult(result.getResponse().getStatus(), (String) body.get("code"));
    }

    private Map<String, Object> read(MvcResult result) throws Exception {
        return mapper.readValue(result.getResponse().getContentAsByteArray(), new TypeReference<>() {});
    }

    private static <T> List<T> getAll(List<Future<T>> futures) throws Exception {
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        return results;
    }

    private static void stop(ExecutorService pool) throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private <T> Future<T> submit(ExecutorService pool, Gate gate, java.util.concurrent.Callable<T> task) {
        return pool.submit(() -> {
            control.lane.set(gate);
            try {
                return task.call();
            } finally {
                control.lane.remove();
            }
        });
    }

    private static void reached(Gate gate) throws InterruptedException {
        assertThat(gate.queried.await(10, TimeUnit.SECONDS))
                .as("controlled query returned: " + gate.method).isTrue();
    }

    private void assertLockWait(Gate gate, Future<?> waiter) throws Exception {
        try (var connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            await().pollInterval(java.time.Duration.ofMillis(25)).atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(() -> {
                        assertThat(waiter.isDone()).isFalse();
                        try (var statement = connection.prepareStatement(
                                "select trx_state from information_schema.innodb_trx where trx_mysql_thread_id=?")) {
                            statement.setLong(1, gate.connectionId);
                            try (var rows = statement.executeQuery()) {
                                assertThat(rows.next()).isTrue();
                                assertThat(rows.getString(1)).isEqualTo("LOCK WAIT");
                            }
                        }
                    });
        }
    }

    private record DecisionResult(int httpStatus, String code) {
    }

    static final class Gate {
        final String method;
        final Object argument;
        final boolean pause;
        final CountDownLatch queried = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile long connectionId;

        Gate(String method, Object argument, boolean pause) {
            this.method = method;
            this.argument = argument;
            this.pause = pause;
        }
    }

    static final class QueryControl {
        final ThreadLocal<Gate> lane = new ThreadLocal<>();
        volatile JdbcTemplate jdbc;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ControlledQueries {
        @Bean
        static QueryControl queryControl() {
            return new QueryControl();
        }

        @Bean
        static BeanPostProcessor mysqlConcurrencyRepositoryDecorator(QueryControl control) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    Class<?> repositoryType = bean instanceof ReservationRepository ? ReservationRepository.class
                            : bean instanceof EquipmentRepository ? EquipmentRepository.class
                            : bean instanceof PlatformUserRepository ? PlatformUserRepository.class : null;
                    if (repositoryType == null) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(repositoryType.getClassLoader(), new Class<?>[]{repositoryType},
                            (proxy, method, args) -> {
                                Gate gate = control.lane.get();
                                boolean selected = gate != null && gate.method.equals(method.getName())
                                        && args != null && args.length > 0 && gate.argument.equals(args[0])
                                        && TransactionSynchronizationManager.isActualTransactionActive();
                                Object result;
                                try {
                                    result = method.invoke(bean, args);
                                } catch (InvocationTargetException exception) {
                                    throw exception.getCause();
                                }
                                if (selected) {
                                    gate.connectionId = control.jdbc.queryForObject("select connection_id()", Long.class);
                                    gate.queried.countDown();
                                    if (gate.pause && !gate.release.await(10, TimeUnit.SECONDS)) {
                                        throw new AssertionError("Timed out waiting to release " + gate.method);
                                    }
                                }
                                return result;
                            });
                }
            };
        }
    }
}
