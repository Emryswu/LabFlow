package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentRequest;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentRequestStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionType;
import com.arthur.labops.payment.channel.ChannelEntryType;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.payment.reconcile.ReconciliationReport;
import com.arthur.labops.payment.reconcile.ReconciliationService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 退款请求本身在发出去的路上失败了。
 *
 * <p>取消已经提交，预约停在 REFUNDING。如果出站调用是发出就不管的，它就会永远停在那里，
 * 而对账救不了它，这原本正是让它发出就不管的理由。请求从没到达渠道，所以渠道没有退款，
 * 我们也没有：两边都还显示着原来那笔付款，完全一致。在之后的结算日，这个订单甚至不会
 * 进入比对，因为两边当天都没有发生任何变动。
 *
 * <p>所以恢复手段必须是一条持久化、会重试的出站请求，而且重试必须带稳定的幂等 key，
 * 否则就变成重复退款的 bug。
 */
@SpringBootTest(properties = {
        "labops.payment.channel.callback-mode=IMMEDIATE",
        "labops.payment.outbound.retry-interval=200ms",
        "labops.payment.channel.bill-directory=target/test-channel-bills/refund-recovery"
})
@AutoConfigureMockMvc
class RefundRequestRecoveryIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 5_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatedPaymentChannel channel;

    @Autowired
    private PaymentOrderRepository orderRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private PaymentRequestRepository requestRepository;

    @Autowired
    private ReconciliationService reconciliationService;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void aRefundRequestThatFailsOnTheWayOutIsRetriedUntilItLands() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("REF-RETRY", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        scenario.payViaApi(orderNo, "student", "student123");
        awaitReservation(reservationId, ReservationStatus.PAID);

        // 等付款安全完成后才设置故障，这样中断落在退款上而不是扣款上。渠道一直不可用，直到
        // 下面恢复：立即发送和重试扫描都可能拿到这条新请求（PaymentDispatchService.attempt
        // 允许这种竞争，两者出示同一个渠道 key），所以只注入一次失败的话，可能被其中一方
        // 消耗掉，另一方却把退款发成功了，“在发出去的路上失败”就不再成立。
        channel.failNextOutbound(Integer.MAX_VALUE);
        assertThat(scenario.cancelAsStudent(reservationId).get("status")).isEqualTo("REFUNDING");

        PaymentRequest failed = awaitFailedRefundRequest(orderNo);
        assertThat(failed.getLastError())
                .as("the refund really went out and failed, rather than never being attempted")
                .isNotBlank();
        assertThat(channel.ledger())
                .as("the failed attempt genuinely did not reach the channel")
                .filteredOn(entry -> entry.orderNo().equals(orderNo)
                        && entry.type() == ChannelEntryType.REFUND)
                .isEmpty();
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.REFUNDING);

        // 渠道恢复了。之后什么都不发生：没有用户请求，没有回调。恢复只能来自平台自己。
        channel.failNextOutbound(0);
        awaitReservation(reservationId, ReservationStatus.CANCELLED);

        PaymentOrder order = orderRepository.findByOrderNo(orderNo).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(PaymentOrderStatus.REFUNDED);
        assertThat(order.netCents()).isZero();

        assertThat(channel.ledger())
                .as("the retry must refund once, not once per attempt")
                .filteredOn(entry -> entry.orderNo().equals(orderNo)
                        && entry.type() == ChannelEntryType.REFUND)
                .hasSize(1);

        LocalDate settlementDate = LocalDate.now(ZoneOffset.UTC);
        channel.writeDailyBill(settlementDate);
        ReconciliationReport report = reconciliationService.reconcile(settlementDate);
        assertThat(report.discrepancies())
                .noneMatch(discrepancy -> discrepancy.orderNo().equals(orderNo));
    }

    private PaymentRequest awaitFailedRefundRequest(String orderNo) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            PaymentRequest refund = requestRepository.findAll().stream()
                    .filter(request -> request.getOrderNo().equals(orderNo)
                            && request.getType() == PaymentTransactionType.REFUND)
                    .findFirst()
                    .orElse(null);
            if (refund != null && refund.getStatus() == PaymentRequestStatus.FAILED) {
                return refund;
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new AssertionError("refund request for " + orderNo + " never recorded a failed attempt");
    }

    private void awaitReservation(Long reservationId, ReservationStatus expected) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            if (reservationRepository.findById(reservationId).orElseThrow().getStatus() == expected) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .as("a stuck REFUNDING reservation is money the platform is holding with no path back")
                .isEqualTo(expected);
    }
}
