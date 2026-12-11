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
 * 数据库兜底扫描。如果本地定时器或 RabbitMQ 延迟消息丢了，它仍会让逾期的待审批预约
 * 过期、关闭已过的付款窗口，并同步设备状态。
 *
 * <p>它还会完成时段已结束的 APPROVED/PAID 预约。没有这一步，它们会永远占着申请人的
 * 配额，每次冲突检查和状态同步都要扫描一份越来越长的历史。
 *
 * <p>每个预约在独立事务里处理，按 Equipment &rarr; Reservation 加锁，和审批、故障报修
 * 顺序一致，所以扫描不会和它们死锁。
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

        // 每次扫描有上限：积压（首次部署、长时间宕机）会分几次扫描消化掉，而不是一次扫描
        // 跑上千个短事务。
        List<Long> endedIds = reservationRepository.findEndedIdsInStatus(
                ReservationStatuses.CONFIRMED, now, PageRequest.of(0, completionBatchSize));
        for (Long reservationId : endedIds) {
            try {
                completionService.completeIfEnded(reservationId, now);
            } catch (Exception exception) {
                log.warn("Failed to complete ended reservation {}", reservationId, exception);
            }
        }

        // 只处理状态可能变化的设备：有已确认时段正在进行（应为 IN_USE），或者它是 IN_USE
        // 而时段可能已经结束。对每台有已确认预约的设备都做同步，每次扫描都要给每台设备
        // 加行锁，而且会随历史增长。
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
