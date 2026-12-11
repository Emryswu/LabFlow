package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.arthur.labops.payment.PaymentController;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentProperties;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 资金路径上的护栏，每一条都对应旧版本可能悄悄出错（而不是大声报错）的一种情况。
 */
@SpringBootTest(properties = {
        "labops.payment.window=10m",
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/guardrails"
})
@AutoConfigureMockMvc
class PaymentGuardrailsIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 6_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatedPaymentChannel channel;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private PaymentOrderRepository orderRepository;

    @Autowired
    private PaymentTransactionRepository transactionRepository;

    @Autowired
    private PaymentProperties paymentProperties;

    @Autowired
    private PaymentRequestRepository requestRepository;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    /**
     * 计费按<em>开始了的</em>分钟收。如果改成截断（{@code Duration.toMinutes()} 就是截断），
     * 59 秒的预约会算成零元，而零价格和免费设备无法区分，于是这个预约会悄悄完全跳过
     * 支付流程。预约没有最短时长，所以这能从公开 API 触发。
     */
    @Test
    void aSubMinuteReservationOnPricedEquipmentIsStillCharged() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("BILL-SUB", HOURLY_PRICE_CENTS);
        Instant start = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = createReservation(equipmentId, start, start.plusSeconds(59));

        assertThat(scenario.approve(reservationId).get("status"))
                .as("a priced reservation must never fall through to the free path")
                .isEqualTo("AWAITING_PAYMENT");

        assertThat(orderRepository.findByOrderNo(PaymentService.orderNoFor(reservationId)).orElseThrow())
                .satisfies(order -> assertThat(order.getAmountCents())
                        .as("59 seconds is one started minute")
                        .isEqualTo(HOURLY_PRICE_CENTS / 60));
    }

    /** 61 秒是开始了两分钟，不是一分钟。 */
    @Test
    void billingRoundsPartMinutesUp() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("BILL-CEIL", HOURLY_PRICE_CENTS);
        Instant start = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = createReservation(equipmentId, start, start.plusSeconds(61));
        scenario.approve(reservationId);

        assertThat(orderRepository.findByOrderNo(PaymentService.orderNoFor(reservationId)).orElseThrow()
                .getAmountCents())
                .isEqualTo(2 * (HOURLY_PRICE_CENTS / 60));
    }

    /**
     * 付款窗口占着时段，所以不能比时段活得更久。两分钟后就开始的预约，不能给它十分钟去付款。
     */
    @Test
    void thePaymentWindowNeverOutlivesTheReservationStart() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("WIN-CLAMP", HOURLY_PRICE_CENTS);
        Instant start = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = createReservation(equipmentId, start, start.plus(1, ChronoUnit.HOURS));

        scenario.approve(reservationId);

        Reservation reservation = reservationRepository.findById(reservationId).orElseThrow();
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.AWAITING_PAYMENT);
        assertThat(reservation.getPaymentDeadline())
                .as("clamped to the start time rather than now + %s", paymentProperties.getWindow())
                .isEqualTo(reservation.getStartTime());
    }

    /**
     * 查看和付款是两种不同的权限。老师有理由查看学生的订单，但动学生的钱不在其中。
     */
    @Test
    void aTeacherMayViewAStudentOrderButNotPayIt() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PERM-SPLIT", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        mockMvc.perform(get("/api/payments/orders/" + orderNo)
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "teacher", "teacher123")))
                .andExpect(status().isOk());

        assertThat(scenario.payViaApi(orderNo, "teacher", "teacher123"))
                .as("only the payer may trigger a charge on their own order")
                .isEqualTo(403);

        Await.settle();
        assertThat(channel.ledger())
                .as("a rejected pay request must not have reached the channel")
                .noneMatch(entry -> entry.orderNo().equals(orderNo));
    }

    /**
     * 字段长度在入口处校验，这样超长的值就到不了数据库，不会以约束冲突的形式返回、
     * 被误认为重复 key 冲突，进而把一笔真实付款当成已记录而丢掉。
     */
    @Test
    void anOversizedCallbackFieldIsRejectedRatherThanMistakenForADuplicate() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("CB-SIZE", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        String oversizedKey = "K".repeat(200);
        mockMvc.perform(post("/api/payments/callback")
                        .header(PaymentController.CALLBACK_TOKEN_HEADER, paymentProperties.getCallbackToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "orderNo", orderNo,
                                "idempotencyKey", oversizedKey,
                                "type", "PAYMENT",
                                "amountCents", 6000,
                                "channelTxnId", "CH-X-1",
                                "status", "SUCCESS",
                                "occurredAt", Instant.now().toString()))))
                .andExpect(status().isBadRequest());

        assertThat(transactionRepository.countByOrderNo(orderNo)).isZero();
    }

    @Test
    void aCallbackWithoutTheChannelTokenIsRejected() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("CB-TOKEN", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        mockMvc.perform(post("/api/payments/callback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "orderNo", orderNo,
                                "idempotencyKey", "CH-NOPE-1",
                                "type", "PAYMENT",
                                "amountCents", 6000,
                                "channelTxnId", "CH-NOPE-1",
                                "status", "SUCCESS",
                                "occurredAt", Instant.now().toString()))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("PAYMENT_CALLBACK_UNAUTHORIZED"));

        assertThat(transactionRepository.countByOrderNo(orderNo)).isZero();
    }

    /**
     * {@code Duration.toSeconds()} 也会截断。500 毫秒的预约是合法的（没有最短时长），
     * 截断到整秒会把它算成零元，又一次和免费设备无法区分。取整必须在秒以下进行，
     * 而不是在秒的边界上。
     */
    @Test
    void aSubSecondReservationOnPricedEquipmentIsStillCharged() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("BILL-MS", HOURLY_PRICE_CENTS);
        Instant start = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = createReservation(equipmentId, start, start.plusMillis(500));

        assertThat(scenario.approve(reservationId).get("status"))
                .as("half a second is still a started minute, not free")
                .isEqualTo("AWAITING_PAYMENT");
        assertThat(orderRepository.findByOrderNo(PaymentService.orderNoFor(reservationId)).orElseThrow()
                .getAmountCents())
                .isEqualTo(HOURLY_PRICE_CENTS / 60);
    }

    /** 60.5 秒是开始了两分钟；在秒的边界上取整会算成一分钟。 */
    @Test
    void billingRoundsSubSecondRemaindersUpToo() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("BILL-FRAC", HOURLY_PRICE_CENTS);
        Instant start = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = createReservation(equipmentId, start, start.plusMillis(60_500));
        scenario.approve(reservationId);

        assertThat(orderRepository.findByOrderNo(PaymentService.orderNoFor(reservationId)).orElseThrow()
                .getAmountCents())
                .isEqualTo(2 * (HOURLY_PRICE_CENTS / 60));
    }

    /**
     * 渠道报告的是结果，不只是事件。说付款 FAILED 的回调不能被当成收到钱记到订单上：
     * 这个字段已经随请求传过来了，忽略它就等于流水记下一笔从没发生过的付款。
     */
    @Test
    void aFailedPaymentCallbackIsNotTreatedAsMoneyReceived() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("CB-FAILED", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        mockMvc.perform(post("/api/payments/callback")
                        .header(PaymentController.CALLBACK_TOKEN_HEADER, paymentProperties.getCallbackToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "orderNo", orderNo,
                                "idempotencyKey", "CH-FAIL-1",
                                "type", "PAYMENT",
                                "amountCents", HOURLY_PRICE_CENTS,
                                "channelTxnId", "CH-FAIL-1",
                                "status", "FAILED",
                                "occurredAt", Instant.now().toString()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(false));

        assertThat(transactionRepository.countByOrderNo(orderNo))
                .as("a failed attempt is not money and does not belong in the money ledger")
                .isZero();
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow())
                .satisfies(order -> {
                    assertThat(order.getPaidCents()).isZero();
                    assertThat(order.getStatus()).isEqualTo(PaymentOrderStatus.AWAITING_PAYMENT);
                });
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.AWAITING_PAYMENT);
    }

    /**
     * 两次真正同时的点击，在预检查上发生竞争，而不是一前一后到达。两个调用方都没做错
     * 什么，所以都不该收到错误：它们请求的是同一个意图，而这个意图已经存在。
     */
    @Test
    void twoSimultaneousPayRequestsBothSucceedAndOweOnePayment() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-RACE2", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        int threads = 6;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int index = 0; index < threads; index++) {
                results.add(pool.submit(() -> {
                    barrier.await(20, TimeUnit.SECONDS);
                    return scenario.payViaApi(orderNo, "student", "student123");
                }));
            }
            for (Future<Integer> result : results) {
                assertThat(result.get(30, TimeUnit.SECONDS))
                        .as("a lost enqueue race is not the caller's problem")
                        .isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(requestRepository.findByOrderNoOrderByIdAsc(orderNo))
                .as("one intent, however many callers asked for it")
                .hasSize(1);
        Await.until("the charge to reach the channel", () -> channel.ledger().stream()
                .anyMatch(entry -> entry.orderNo().equals(orderNo)));
        Await.settle();
        assertThat(channel.ledger())
                .filteredOn(entry -> entry.orderNo().equals(orderNo))
                .hasSize(1);
    }

    private Long createReservation(Long equipmentId, Instant start, Instant end) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "equipmentId", equipmentId,
                                "purpose", "计费边界测试 " + UUID.randomUUID(),
                                "startTime", start.toString(),
                                "endTime", end.toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        Map<String, Object> body =
                objectMapper.readValue(result.getResponse().getContentAsByteArray(), new TypeReference<>() {});
        return Long.valueOf(String.valueOf(body.get("id")));
    }
}
