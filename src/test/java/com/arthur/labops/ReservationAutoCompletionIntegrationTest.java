package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.arthur.labops.audit.OperationLogRepository;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationPaymentGateway;
import com.arthur.labops.reservation.ReservationPaymentTimeoutService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.reservation.expiry.ReservationCompletionService;
import com.arthur.labops.reservation.expiry.ReservationExpirationService;
import com.arthur.labops.reservation.expiry.ReservationExpiryCompensationJob;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Confirmed reservations whose slot is over must leave the occupied and quota
 * sets on their own. Before this, only a teacher's manual "complete" did that,
 * so forgotten ones blocked the requester's quota forever and every scan kept
 * reading them.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auto-completion;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "labops.demo-data.enabled=false",
        "labops.reservation-expiry.scan-interval=3600000",
        "labops.payment.outbound.retry-interval=1h",
        "labops.reservation-max-active-per-user=1"
})
@AutoConfigureMockMvc
@Import(ReservationAutoCompletionIntegrationTest.RecordingConfiguration.class)
class ReservationAutoCompletionIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private ReservationRepository reservations;
    @Autowired private EquipmentRepository equipment;
    @Autowired private PlatformUserRepository users;
    @Autowired private OperationLogRepository operationLogs;
    @Autowired private ReservationPaymentGateway paymentGateway;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ReservationExpiryCompensationJob compensationJob;
    @Autowired private RecordingEquipmentStatusService equipmentStatusService;
    @Autowired private ReservationExpirationService expirationService;
    @Autowired private ReservationPaymentTimeoutService paymentTimeoutService;
    @Autowired private ReservationCompletionService completionService;

    @BeforeEach
    void closeEverythingOpen() {
        TestAuth.clearCache();
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction ->
                reservations.findAll().stream()
                        .filter(reservation -> ReservationStatuses.QUOTA.contains(reservation.getStatus()))
                        .forEach(Reservation::cancel));
    }

    @Test
    void endedApprovedReservationStopsHoldingTheRequestersQuota() throws Exception {
        PlatformUser student = users.findByUsername("student").orElseThrow();
        Instant ended = Instant.now().minus(2, ChronoUnit.DAYS);
        Long usedId = save(newEquipment(), student, ended, ended.plus(1, ChronoUnit.HOURS), Reservation::approve);
        String token = bearer(mvc, mapper, "student", "student123");
        Long next = newEquipment().getId();
        Instant start = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        mvc.perform(createRequest(token, next, start))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_QUOTA_EXCEEDED"));

        compensationJob.expireOverduePendingReservations();

        assertThat(reservations.findById(usedId).orElseThrow().getStatus()).isEqualTo(ReservationStatus.COMPLETED);
        assertThat(operationLogs.findAll()).anySatisfy(log -> {
            assertThat(log.getAction()).isEqualTo("RESERVATION_AUTO_COMPLETED");
            assertThat(log.getTargetId()).isEqualTo(usedId);
        });
        mvc.perform(createRequest(token, next, start)).andExpect(status().isCreated());
    }

    /**
     * Every slot-holding status needs a way out once its time is over: a deadline
     * or the end of the slot. A new status added to OCCUPIED without one fails
     * here, because the switch below has no default.
     */
    @ParameterizedTest(name = "{0} leaves the occupied set after its slot is over")
    @MethodSource("occupiedStatuses")
    void everyOccupiedStatusIsReleasedByOneScanOnceItsSlotIsOver(ReservationStatus occupied) {
        PlatformUser student = users.findByUsername("student").orElseThrow();
        Instant start = Instant.now().minus(3, ChronoUnit.HOURS);
        Instant past = Instant.now().minusSeconds(1);
        Long id = save(newEquipment(), student, start, start.plus(1, ChronoUnit.HOURS), reservation -> {
            switch (occupied) {
                case APPROVED -> reservation.approve();
                case PAID -> reservation.markPaid();
                case AWAITING_PAYMENT -> reservation.awaitPayment(past);
                case PENDING, REJECTED, CANCELLED, EXPIRED, COMPLETED, REFUNDING ->
                        throw new AssertionError(occupied + " does not hold a slot");
            }
        });

        compensationJob.expireOverduePendingReservations();

        assertThat(reservations.findById(id).orElseThrow().getStatus())
                .as("%s must not keep the slot and the quota after the slot is over", occupied)
                .isNotIn(ReservationStatuses.OCCUPIED)
                .isNotIn(ReservationStatuses.QUOTA);
    }

    @Test
    void scanOnlySyncsEquipmentWhoseStatusCanChange() {
        PlatformUser student = users.findByUsername("student").orElseThrow();
        Instant now = Instant.now();
        Equipment history = newEquipment();
        save(history, student, now.minus(5, ChronoUnit.DAYS), now.minus(5, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS),
                Reservation::approve);
        Equipment future = newEquipment();
        save(future, student, now.plus(2, ChronoUnit.DAYS), now.plus(2, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS),
                Reservation::approve);
        Equipment inUse = newEquipment();
        save(inUse, student, now.minus(30, ChronoUnit.MINUTES), now.plus(30, ChronoUnit.MINUTES), Reservation::approve);

        compensationJob.expireOverduePendingReservations();
        assertThat(equipment.findById(inUse.getId()).orElseThrow().getStatus()).isEqualTo(EquipmentStatus.IN_USE);

        equipmentStatusService.clearSynced();
        compensationJob.expireOverduePendingReservations();

        List<Long> synced = equipmentStatusService.synced();
        assertThat(synced)
                .as("a steady-state scan must not lock equipment whose only reservations are over or not started")
                .doesNotContain(history.getId(), future.getId())
                .contains(inUse.getId());
    }

    @Test
    void scanWithACompletionBacklogLeavesHistoryOnlyEquipmentAlone() {
        PlatformUser student = users.findByUsername("student").orElseThrow();
        Instant now = Instant.now();
        Equipment drainedFirst = newEquipment();
        save(drainedFirst, student, now.minus(9, ChronoUnit.DAYS), now.minus(9, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS),
                Reservation::approve);
        Equipment stillInBacklog = newEquipment();
        save(stillInBacklog, student, now.minus(8, ChronoUnit.DAYS), now.minus(8, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS),
                Reservation::approve);
        // One completion per scan, so the second ended reservation is still
        // APPROVED when this scan picks the equipment to sync: a backlog right
        // after deploy looks exactly like this, only thousands of rows long.
        ReservationExpiryCompensationJob oneAtATime = new ReservationExpiryCompensationJob(
                reservations, expirationService, paymentTimeoutService, completionService,
                equipment, equipmentStatusService, 1);

        equipmentStatusService.clearSynced();
        oneAtATime.expireOverduePendingReservations();

        assertThat(reservations.findById(stillInBacklogReservation(stillInBacklog)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.APPROVED);
        assertThat(equipmentStatusService.synced())
                .as("equipment whose only confirmed reservation is over must not be locked while the backlog drains")
                .doesNotContain(stillInBacklog.getId());
    }

    private Long stillInBacklogReservation(Equipment target) {
        return reservations.findAll().stream()
                .filter(reservation -> reservation.getEquipment().getId().equals(target.getId()))
                .findFirst().orElseThrow().getId();
    }

    static Stream<ReservationStatus> occupiedStatuses() {
        return ReservationStatuses.OCCUPIED.stream().sorted();
    }

    private Long save(Equipment target, PlatformUser requester, Instant start, Instant end,
                      java.util.function.Consumer<Reservation> state) {
        return new TransactionTemplate(transactionManager).execute(transaction -> {
            Reservation reservation = new Reservation(target, requester.getId(), requester.getDisplayName(),
                    "自动完成回归", start, end, start);
            state.accept(reservation);
            Reservation saved = reservations.saveAndFlush(reservation);
            if (saved.getStatus() == ReservationStatus.AWAITING_PAYMENT) {
                paymentGateway.openOrder(saved, 3_000L);
            }
            return saved.getId();
        });
    }

    private Equipment newEquipment() {
        return equipment.saveAndFlush(new Equipment(
                "AUTO-" + UUID.randomUUID().toString().substring(0, 8), "自动完成测试设备", "测试", "A101"));
    }

    private org.springframework.test.web.servlet.RequestBuilder createRequest(String token, Long equipmentId,
                                                                              Instant start) throws Exception {
        return post("/api/reservations")
                .header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of(
                        "equipmentId", equipmentId,
                        "purpose", "自动完成后新单",
                        "startTime", start.toString(),
                        "endTime", start.plus(1, ChronoUnit.HOURS).toString())));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RecordingConfiguration {
        @Bean
        @Primary
        RecordingEquipmentStatusService recordingEquipmentStatusService(
                EquipmentRepository equipment,
                com.arthur.labops.workorder.FaultWorkOrderRepository workOrders,
                ReservationRepository reservations) {
            return new RecordingEquipmentStatusService(equipment, workOrders, reservations);
        }
    }

    /** Records which equipment each scan locks and syncs. */
    static class RecordingEquipmentStatusService extends EquipmentStatusService {
        private final List<Long> synced = new CopyOnWriteArrayList<>();

        RecordingEquipmentStatusService(EquipmentRepository equipment,
                                        com.arthur.labops.workorder.FaultWorkOrderRepository workOrders,
                                        ReservationRepository reservations) {
            super(equipment, workOrders, reservations);
        }

        // Public so calls reach the target through the transactional proxy.
        public void clearSynced() {
            synced.clear();
        }

        public List<Long> synced() {
            return List.copyOf(synced);
        }

        @Override
        @Transactional
        public void sync(Long equipmentId) {
            synced.add(equipmentId);
            super.sync(equipmentId);
        }
    }
}
