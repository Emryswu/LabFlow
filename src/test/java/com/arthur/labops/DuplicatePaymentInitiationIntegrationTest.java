package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.channel.ChannelEntryType;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.payment.reconcile.ReconciliationReport;
import com.arthur.labops.payment.reconcile.ReconciliationService;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 重复<em>发起</em>付款，这和重复回调是两回事，回调幂等管不到它。
 *
 * <p>从让渠道扣款到回调返回之间，订单仍是 AWAITING_PAYMENT。这期间的第二次请求会
 * 产生第二笔<strong>真实的</strong>渠道交易，带着自己的交易 id，所以入站那一侧的幂等
 * key 根本没有机会匹配上。
 *
 * <p>最麻烦的是对账在这里救不了我们：渠道收了两次，流水也记了两次，两边算出来的净额
 * 一样（都是错的），账看起来完美无缺。唯一的防线是<em>出站</em>请求上稳定的幂等 key。
 */
@SpringBootTest(properties = {
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/duplicate-initiation"
})
@AutoConfigureMockMvc
class DuplicatePaymentInitiationIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 6_000L;
    private static final long EXPECTED_AMOUNT_CENTS = 12_000L;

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
    private ReconciliationService reconciliationService;

    @Autowired
    private com.arthur.labops.payment.PaymentRequestRepository requestRepository;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    private java.util.List<com.arthur.labops.payment.channel.ChannelEntry> channelPayments(String orderNo) {
        return channel.ledger().stream()
                .filter(entry -> entry.orderNo().equals(orderNo) && entry.type() == ChannelEntryType.PAYMENT)
                .toList();
    }

    @Test
    void payingTwiceBeforeTheCallbackLandsChargesTheUserOnlyOnce() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-TWICE", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 2);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        // 用户点了付款，看起来没反应（回调还没回来），又点了一次。两次时订单都还是
        // AWAITING_PAYMENT。
        assertThat(scenario.payViaApi(orderNo, "student", "student123")).isEqualTo(200);
        scenario.payViaApi(orderNo, "student", "student123");

        // 一个意图，所以只有一条出站请求。由幂等 key 上的唯一索引同步裁决，在任何东西到达
        // 渠道之前。
        assertThat(requestRepository.findByOrderNoOrderByIdAsc(orderNo))
                .as("a second tap must not owe a second payment")
                .hasSize(1);

        Await.until("the charge to reach the channel", () -> !channelPayments(orderNo).isEmpty());
        Await.settle();

        assertThat(channelPayments(orderNo))
                .as("one order, one full payment — a second tap must not create a second real charge")
                .hasSize(1);

        channel.deliverPending();

        assertThat(transactionRepository.countByOrderNo(orderNo)).isEqualTo(1L);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getPaidCents())
                .as("the user must be charged the order amount, not twice it")
                .isEqualTo(EXPECTED_AMOUNT_CENTS);

        // 对账故意放在最后检查：不管怎样它都会报“平”，这正是它不能作为这个 bug 防线的原因。
        LocalDate settlementDate = LocalDate.now(ZoneOffset.UTC);
        channel.writeDailyBill(settlementDate);
        ReconciliationReport report = reconciliationService.reconcile(settlementDate);
        assertThat(report.discrepancies())
                .noneMatch(discrepancy -> discrepancy.orderNo().equals(orderNo));
    }
}
