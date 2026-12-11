package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.reservation.ReservationClosure;
import com.arthur.labops.reservation.ReservationClosureService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A paid slot that has already ended has been used, so cancelling it must not
 * refund anything. The cut-off is the slot's end time itself, not whether the
 * completion job has happened to mark the booking COMPLETED yet.
 */
@SpringBootTest(properties = {
        "labops.payment.window=10m",
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/cancel-after-slot-end",
        "spring.datasource.url=jdbc:h2:mem:cancel-after-slot-end;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE"
})
@AutoConfigureMockMvc
class ReservationCancelAfterSlotEndIntegrationTest {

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
    private ReservationRepository reservationRepository;

    @Autowired
    private ReservationClosureService closureService;

    @Autowired
    private JdbcTemplate jdbc;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void cancellingAPaidSlotThatHasEndedIsRejectedAndRefundsNothing() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = paidReservationWithSlot(now.minus(2, ChronoUnit.HOURS), now.minus(1, ChronoUnit.HOURS));

        mockMvc.perform(patch("/api/reservations/" + reservationId + "/cancel")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_SLOT_ENDED"));

        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .as("the completion job has not run, yet the used slot still may not be refunded")
                .isEqualTo(ReservationStatus.PAID);
        assertThat(orderRepository.findByOrderNo(PaymentService.orderNoFor(reservationId)).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.PAID);
    }

    @Test
    void closingAnEndedPaidSlotFromAnyCallerIsNotPossible() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = paidReservationWithSlot(now.minus(2, ChronoUnit.HOURS), now);

        assertThat(closureService.close(reservationRepository.findById(reservationId).orElseThrow(), now))
                .as("work-order cancellation goes through close() too; an end time equal to now counts as ended")
                .isEqualTo(ReservationClosure.NOT_CLOSEABLE);
    }

    @Test
    void cancellingAPaidSlotThatIsStillRunningStillRequestsAFullRefund() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Long reservationId = paidReservationWithSlot(now.minus(30, ChronoUnit.MINUTES), now.plus(30, ChronoUnit.MINUTES));

        scenario.cancelAsStudent(reservationId);

        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .as("current rule: a booking cancelled mid-slot is refunded in full")
                .isEqualTo(ReservationStatus.REFUNDING);
    }

    private Long paidReservationWithSlot(Instant start, Instant end) throws Exception {
        Long equipmentId = scenario.createPricedEquipment("END-CXL", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        channel.charge(PaymentService.orderNoFor(reservationId), HOURLY_PRICE_CENTS);
        channel.deliverPending();
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PAID);
        jdbc.update("update equipment_reservations set start_time = ?, end_time = ? where id = ?",
                Timestamp.from(start), Timestamp.from(end), reservationId);
        return reservationId;
    }
}
