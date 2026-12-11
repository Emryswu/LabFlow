package com.arthur.labops.reservation.expiry;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.reservation.ReservationPaymentTimeoutService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatuses;

/**
 * Database safety-net scan. If the local timer or a RabbitMQ delay message is
 * lost, this still expires overdue pending reservations, closes elapsed payment
 * windows, and syncs equipment status.
 *
 * <p>It also completes APPROVED/PAID reservations whose slot has ended. Without
 * that they would hold the requester's quota forever, and every conflict check
 * and status sync would keep scanning a growing history.
 *
 * <p>Each reservation is handled in its own transaction and locked Equipment
 * &rarr; Reservation, the same order as approval and fault reporting, so the
 * scan cannot deadlock with them.
 */
@Component
public class ReservationExpiryCompensationJob {

    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryCompensationJob.class);

    private final ReservationRepository reservationRepository;
    private final ReservationExpirationService expirationService;
    private final ReservationPaymentTimeoutService paymentTimeoutService;
    private final ReservationCompletionService completionService;
    private final EquipmentRepository equipmentRepository;
    private final EquipmentStatusService equipmentStatusService;
    private final int completionBatchSize;

    public ReservationExpiryCompensationJob(ReservationRepository reservationRepository,
                                            ReservationExpirationService expirationService,
                                            ReservationPaymentTimeoutService paymentTimeoutService,
                                            ReservationCompletionService completionService,
                                            EquipmentRepository equipmentRepository,
                                            EquipmentStatusService equipmentStatusService,
                                            @Value("${labops.reservation-completion.batch-size:500}")
                                            int completionBatchSize) {
        this.reservationRepository = reservationRepository;
        this.expirationService = expirationService;
        this.paymentTimeoutService = paymentTimeoutService;
        this.completionService = completionService;
        this.equipmentRepository = equipmentRepository;
        this.equipmentStatusService = equipmentStatusService;
        this.completionBatchSize = completionBatchSize;
    }

    @Scheduled(fixedDelayString = "${labops.reservation-expiry.scan-interval:30000}")
    public void expireOverduePendingReservations() {
        Instant now = Instant.now();
        List<Long> overdueIds = new ArrayList<>(reservationRepository.findOverduePendingIds(now));
        for (Long reservationId : overdueIds) {
            try {
                expirationService.expireIfPending(reservationId);
            } catch (Exception exception) {
                log.warn("Failed to expire reservation {}", reservationId, exception);
            }
        }

        List<Long> overduePaymentIds = new ArrayList<>(reservationRepository.findOverdueAwaitingPaymentIds(now));
        for (Long reservationId : overduePaymentIds) {
            try {
                paymentTimeoutService.closeIfPaymentWindowElapsed(reservationId);
            } catch (Exception exception) {
                log.warn("Failed to close overdue payment for reservation {}", reservationId, exception);
            }
        }

        // Bounded per scan: a backlog (first deploy, long outage) drains over a few
        // scans instead of one scan holding thousands of short transactions.
        List<Long> endedIds = reservationRepository.findEndedIdsInStatus(
                ReservationStatuses.CONFIRMED, now, PageRequest.of(0, completionBatchSize));
        for (Long reservationId : endedIds) {
            try {
                completionService.completeIfEnded(reservationId, now);
            } catch (Exception exception) {
                log.warn("Failed to complete ended reservation {}", reservationId, exception);
            }
        }

        // Only equipment whose status can change: a confirmed slot is in progress
        // (should be IN_USE), or it is IN_USE and its slot may have closed. Syncing
        // every device with any confirmed reservation took a row lock per device on
        // every scan and grew with history.
        TreeSet<Long> equipmentIds = new TreeSet<>(
                reservationRepository.findEquipmentIdsWithReservationsInProgress(
                        ReservationStatuses.CONFIRMED, now));
        equipmentIds.addAll(equipmentRepository.findIdsByStatus(EquipmentStatus.IN_USE));
        for (Long equipmentId : equipmentIds) {
            try {
                equipmentStatusService.sync(equipmentId);
            } catch (Exception exception) {
                log.warn("Failed to sync equipment {}", equipmentId, exception);
            }
        }
    }
}
