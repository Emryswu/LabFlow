package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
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

import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 付款窗口的端到端测试。
 *
 * <p>已批准但未付款的预约占着日程时段，否则别人会在用户付款到一半时把时段抢走。
 * 这也是窗口要短、超时必须归还时段的原因：放弃了的结账不能一直占着设备，直到
 * 预约本身的结束时间。
 */
@SpringBootTest(properties = {
        "labops.payment.window=500ms",
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/payment-window"
})
@AutoConfigureMockMvc
class ReservationPaymentWindowIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 3_000L;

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

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void awaitingPaymentHoldsTheSlotAndTimingOutGivesItBack() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-WIN", HOURLY_PRICE_CENTS);
        Instant start = Instant.now().plus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        Instant end = start.plus(2, ChronoUnit.HOURS);

        Long first = createReservation(equipmentId, start, end);
        Long second = createReservation(equipmentId, start, end);

        // 重叠的 PENDING 申请可以共存；真正锁定时段的是审批。
        mockMvc.perform(decision(first))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_PAYMENT"));

        mockMvc.perform(decision(second))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_CONFLICT"));

        String orderNo = PaymentService.orderNoFor(first);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.AWAITING_PAYMENT);
        assertThat(reservationRepository.findById(first).orElseThrow().getPaymentDeadline()).isNotNull();

        awaitStatus(first, ReservationStatus.EXPIRED);

        Reservation closed = reservationRepository.findById(first).orElseThrow();
        assertThat(closed.getPaymentDeadline())
                .as("a closed reservation must not keep a deadline pointing at nothing")
                .isNull();
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .as("timing out closes the order, it does not leave it collectable")
                .isEqualTo(PaymentOrderStatus.CLOSED);

        // 时段又空出来了，所以排第二的申请现在可以被批准。
        mockMvc.perform(decision(second))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_PAYMENT"));
    }

    @Test
    void payingBeforeTheWindowClosesConfirmsTheReservation() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-INTIME", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        channel.charge(orderNo, HOURLY_PRICE_CENTS);
        assertThat(channel.deliverPending()).isEqualTo(1);

        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PAID);

        // 窗口现在已经过了，但截止处理看到的是 PAID 预约，必须放过它：做决定的是状态校验，
        // 不是定时器。
        TimeUnit.MILLISECONDS.sleep(900);
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PAID);
    }

    @Test
    void cancellingAfterPaymentRefundsAndOnlyThenClosesTheReservation() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-REFUND", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        channel.charge(orderNo, HOURLY_PRICE_CENTS);
        channel.deliverPending();

        assertThat(scenario.cancelAsStudent(reservationId).get("status")).isEqualTo("REFUNDING");
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .as("cancelling paid money does not close the reservation until the refund lands")
                .isEqualTo(ReservationStatus.REFUNDING);

        // 退款请求在提交后由线程池线程发出，所以要等它到达渠道，再处理它排队的回调。
        Await.until("the refund to reach the channel", () -> channel.ledger().stream()
                .anyMatch(entry -> entry.orderNo().equals(orderNo)
                        && entry.type() == com.arthur.labops.payment.channel.ChannelEntryType.REFUND));
        assertThat(channel.deliverPending()).isEqualTo(1);

        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.REFUNDED);
    }

    private void awaitStatus(Long reservationId, ReservationStatus expected) throws Exception {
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

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder decision(Long id)
            throws Exception {
        return patch("/api/reservations/" + id + "/decision")
                .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "teacher", "teacher123"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVED")));
    }

    private Long createReservation(Long equipmentId, Instant start, Instant end) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "equipmentId", equipmentId,
                                "purpose", "支付窗口测试 " + UUID.randomUUID(),
                                "startTime", start.toString(),
                                "endTime", end.toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        Map<String, Object> body =
                objectMapper.readValue(result.getResponse().getContentAsByteArray(), new TypeReference<>() {});
        return Long.valueOf(String.valueOf(body.get("id")));
    }
}
