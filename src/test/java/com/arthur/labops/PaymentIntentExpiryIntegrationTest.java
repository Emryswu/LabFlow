package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentIdempotency;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentRequestStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.channel.ChannelEntryType;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 出站意图在等待重试期间可能不再成立。
 *
 * <p>重试让出站这一侧变得可靠。可靠不等于正确：一条预约已经过期的付款请求不能再发出去，
 * 只问“渠道接受了没有”的重试循环，会高高兴兴地为平台已经让给别人的时段扣款。
 *
 * <p>补偿退款最终确实会把钱退回去，但那是补救，不是借口：平台不应该收一笔明知
 * 马上就要退回的钱。
 *
 * <p>做法和预约截止一样：意图有结论时撤掉它，<em>并且</em>在触发路径上做校验，
 * 因为撤掉只是清理，让迟到的尝试安全的是校验。
 */
@SpringBootTest(properties = {
        "labops.payment.window=500ms",
        "labops.payment.outbound.retry-interval=200ms",
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/intent-expiry"
})
@AutoConfigureMockMvc
class PaymentIntentExpiryIntegrationTest {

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
    private PaymentRequestRepository requestRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void aPaymentIntentIsAbandonedWhenItsWindowClosesInsteadOfBeingRetried() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("INTENT-EXP", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 2);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        // 在整个付款窗口内让渠道保持不可用。排队的发送和重试扫描都可能在任何一方记下失败
        // 之前看到同一个待发送的意图。
        channel.failNextOutbound(Integer.MAX_VALUE);
        assertThat(scenario.payViaApi(orderNo, "student", "student123")).isEqualTo(200);

        // 等待期间，付款窗口过去，时段被归还。
        awaitReservation(reservationId, ReservationStatus.EXPIRED);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.CLOSED);

        // 现在让渠道恢复：零星的重试应该已经没法扣款了。
        channel.failNextOutbound(0);

        String payKey = PaymentIdempotency.payment(orderNo);
        Await.until("the payment intent to be abandoned", Duration.ofSeconds(30),
                () -> requestRepository.findByIdempotencyKey(payKey)
                        .filter(request -> request.getStatus() == PaymentRequestStatus.OBSOLETE)
                        .isPresent());

        // 远远超过重试退避时间。不应该有任何扣款。
        TimeUnit.SECONDS.sleep(8);

        assertThat(channel.ledger())
                .as("the platform must not charge for a reservation it has already given away")
                .noneMatch(entry -> entry.orderNo().equals(orderNo)
                        && entry.type() == ChannelEntryType.PAYMENT);
        assertThat(channel.discardPending())
                .as("and therefore no callback should be waiting either")
                .isZero();

        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .as("no charge means nothing to refund, so the order stays closed")
                .isEqualTo(PaymentOrderStatus.CLOSED);
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
    }

    private void awaitReservation(Long reservationId, ReservationStatus expected) throws Exception {
        Instant deadline = Instant.now().plusSeconds(15);
        while (Instant.now().isBefore(deadline)) {
            if (reservationRepository.findById(reservationId).orElseThrow().getStatus() == expected) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(expected);
    }
}
