package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentController;
import com.arthur.labops.payment.PaymentDispatchService;
import com.arthur.labops.payment.PaymentIdempotency;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentProperties;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentRequestStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.channel.ChannelEntryType;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.user.SystemAccountInitializer;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 渠道说 SUCCESS，不等于渠道说得对。
 *
 * <p>之前每一轮保护的都是资金变动的<em>投递</em>：回调只落地一次，出站请求能扛过失败，
 * 预约失效时意图也随之失效。从没有人问过一次资金变动上的金额，对它要结清的订单来说
 * 合不合理。来什么数就记什么的流水，就能被人告知一笔 6000 分的预约用一分钱付清了。
 */
@SpringBootTest(properties = {
        "labops.payment.window=10m",
        "labops.payment.channel.callback-mode=IMMEDIATE",
        "labops.payment.channel.bill-directory=target/test-channel-bills/amount-invariants"
})
@AutoConfigureMockMvc
class PaymentAmountInvariantsIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 6_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatedPaymentChannel channel;

    @Autowired
    private PaymentOrderRepository orderRepository;

    @Autowired
    private PaymentTransactionRepository transactionRepository;

    @Autowired
    private PaymentRequestRepository requestRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private FaultWorkOrderRepository workOrderRepository;

    @Autowired
    private PaymentDispatchService dispatchService;

    @Autowired
    private PaymentProperties paymentProperties;

    @Autowired
    private JdbcTemplate jdbc;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    /**
     * 少于订单应付金额的付款不能把订单结清。不加判断就把金额记上并把订单标为 PAID，
     * 等于一分钱就能买下一次预约：金额是回调带来的，不去比对就是流水选择相信别人塞给它的数字。
     */
    @Test
    void aPaymentForLessThanTheAmountDueDoesNotSettleTheOrder() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("AMT-UNDER", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        postCallback(orderNo, "CH-UNDER-1", "PAYMENT", 1L, "SUCCESS")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(false));

        assertThat(transactionRepository.countByOrderNo(orderNo))
                .as("an amount that settles nothing does not belong on the order")
                .isZero();
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow())
                .satisfies(order -> {
                    assertThat(order.getPaidCents()).isZero();
                    assertThat(order.getStatus()).isEqualTo(PaymentOrderStatus.AWAITING_PAYMENT);
                });
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .as("one cent must not buy a 6000-cent booking")
                .isEqualTo(ReservationStatus.AWAITING_PAYMENT);
    }

    /** 对照组：实际应付的金额照常结清订单。 */
    @Test
    void aPaymentForExactlyTheAmountDueSettlesTheOrder() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("AMT-EXACT", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        postCallback(orderNo, "CH-EXACT-1", "PAYMENT", HOURLY_PRICE_CENTS, "SUCCESS")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true));

        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.PAID);
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PAID);
    }

    /**
     * 退款超过实际付款，会让 {@code refundedCents} 超过 {@code paidCents}，订单净额变成
     * 负数：平台自己的账反过来声称，用户付过钱的预约，渠道还欠平台钱。
     */
    @Test
    void aRefundLargerThanWhatWasPaidIsRejected() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("AMT-OVER", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);
        channel.charge(orderNo, HOURLY_PRICE_CENTS);

        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.PAID);

        postCallback(orderNo, "CH-OVER-1", "REFUND", 2 * HOURLY_PRICE_CENTS, "SUCCESS")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(false));

        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow())
                .satisfies(order -> {
                    assertThat(order.getRefundedCents())
                            .as("a refund can never exceed what the channel is holding")
                            .isZero();
                    assertThat(order.netCents()).isNotNegative();
                    assertThat(order.getStatus()).isEqualTo(PaymentOrderStatus.PAID);
                });
    }

    /**
     * 金额过期的重试，这是到目前为止加的所有校验都挡不住的那种情况。
     *
     * <p>一次取消欠一笔全额退款，第一次尝试失败了，重试之前运营人员又在渠道那边退了一部分。
     * 重试的校验只问“还有没有可退的”，而确实还有，于是它发出了请求创建时冻结在里面的金额。
     * 结果两边记的退款都超过了实际付款，而因为两边一致，对账会报账是平的。
     */
    @Test
    void aRefundRetryDoesNotSendAnAmountThatIsNoLongerOwed() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("AMT-STALE", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);
        channel.charge(orderNo, HOURLY_PRICE_CENTS);

        String refundKey = PaymentIdempotency.cancellationRefund(orderNo);
        channel.failNextOutbound(1);
        scenario.cancelAsStudent(reservationId);
        Await.until("the cancellation refund to fail its first attempt", () ->
                requestRepository.findByIdempotencyKey(refundKey)
                        .filter(request -> request.getStatus() == PaymentRequestStatus.FAILED)
                        .isPresent());

        // 我们的请求还卡着的时候，运营人员直接在渠道那边退了一部分。回调到了，所以本地流水
        // 是知道的。
        channel.refund(orderNo, 2_000L);
        Await.until("the out-of-band partial refund to be recorded", () ->
                orderRepository.findByOrderNo(orderNo).orElseThrow().getRefundedCents() == 2_000L);

        // 暂时隐藏工单的系统报告人来令真实写入失败。作废状态必须随同回滚，
        // 否则后续补偿扫描会永远找不到这条请求。
        String systemReporter = SystemAccountInitializer.SYSTEM_USERNAME;
        String hiddenReporter = "system-hidden-for-amount-test";
        assertThat(jdbc.update("update platform_users set username=? where username=?",
                hiddenReporter, systemReporter)).isOne();
        try {
            assertThatThrownBy(() -> dispatchService.attempt(refundKey))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("系统账号缺失");
            assertThat(requestRepository.findByIdempotencyKey(refundKey).orElseThrow().getStatus())
                    .isEqualTo(PaymentRequestStatus.FAILED);
            assertThat(workOrderRepository.existsByDiscrepancyKey("outbound|" + refundKey)).isFalse();
        } finally {
            jdbc.update("update platform_users set username=? where username=?", systemReporter, hiddenReporter);
        }

        dispatchService.attempt(refundKey);
        Await.settle();

        long refundedToChannel = channel.ledger().stream()
                .filter(entry -> entry.orderNo().equals(orderNo))
                .filter(entry -> entry.type() == ChannelEntryType.REFUND)
                .mapToLong(entry -> entry.amountCents())
                .sum();
        assertThat(refundedToChannel)
                .as("the platform must never refund more than it took")
                .isLessThanOrEqualTo(HOURLY_PRICE_CENTS);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().netCents())
                .as("net held by the channel can never go negative")
                .isNotNegative();
        assertThat(requestRepository.findByIdempotencyKey(refundKey).orElseThrow().getStatus())
                .as("an intent whose amount no longer matches reality must not stay sendable")
                .isEqualTo(PaymentRequestStatus.OBSOLETE);
        assertThat(workOrderRepository.existsByDiscrepancyKey("outbound|" + refundKey))
                .as("the platform cannot decide on its own whether the operator's refund replaced ours")
                .isTrue();
    }

    @Test
    void consecutiveSynchronousRejectionsExhaustTheRetryBudgetWithoutCharging() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("AMT-REJECT", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);
        String key = PaymentIdempotency.payment(orderNo);

        // 若第九次被发出，它会成功扣款；上限以内每次都在发送线程同步被拒。
        channel.rejectNextOutboundFinal(8);
        assertThat(scenario.payViaApi(orderNo, "student", "student123")).isEqualTo(200);

        Await.until("all eight synchronous rejections to exhaust the retry budget", () ->
                requestRepository.findByIdempotencyKey(key)
                        .filter(request -> request.getStatus() == PaymentRequestStatus.ABANDONED)
                        .isPresent());
        var request = requestRepository.findByIdempotencyKey(key).orElseThrow();
        assertThat(request.getAttempts()).isEqualTo(8);
        assertThat(request.getChannelAttempt()).isEqualTo(8);
        assertThat(workOrderRepository.existsByDiscrepancyKey("outbound|" + key)).isTrue();
        dispatchService.attempt(key);
        assertThat(channel.ledger()).noneMatch(entry -> entry.orderNo().equals(orderNo));
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getPaidCents()).isZero();
    }

    private org.springframework.test.web.servlet.ResultActions postCallback(
            String orderNo, String key, String type, long amountCents, String status) throws Exception {
        return mockMvc.perform(post("/api/payments/callback")
                .header(PaymentController.CALLBACK_TOKEN_HEADER, paymentProperties.getCallbackToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of(
                        "orderNo", orderNo,
                        "idempotencyKey", key,
                        "type", type,
                        "amountCents", amountCents,
                        "channelTxnId", key,
                        "status", status,
                        "occurredAt", Instant.now().toString()))));
    }
}
