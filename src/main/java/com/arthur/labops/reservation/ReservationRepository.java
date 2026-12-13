package com.arthur.labops.reservation;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReservationRepository extends JpaRepository<Reservation, Long>, JpaSpecificationExecutor<Reservation> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select reservation
            from Reservation reservation
            where reservation.equipment.id = :equipmentId
              and reservation.status in :statuses
              and reservation.startTime < :requestedEnd
              and reservation.endTime > :requestedStart
              and (:excludeId is null or reservation.id <> :excludeId)
            order by reservation.id
            """)
    java.util.List<Reservation> findConflictsForUpdate(
            @Param("equipmentId") Long equipmentId,
            @Param("statuses") Collection<ReservationStatus> statuses,
            @Param("requestedEnd") Instant requestedEnd,
            @Param("requestedStart") Instant requestedStart,
            @Param("excludeId") Long excludeId);

    /**
     * {@link #findConflictsForUpdate} 的只读版本，一次处理整页待审批申请：这些设备上所有
     * 与时间窗口有交集的占位预约。调用方再用 {@link Reservation#overlaps} 逐个筛选候选。
     */
    @Query("""
            select reservation
            from Reservation reservation
            where reservation.equipment.id in :equipmentIds
              and reservation.status in :statuses
              and reservation.startTime < :windowEnd
              and reservation.endTime > :windowStart
            order by reservation.startTime, reservation.id
            """)
    java.util.List<Reservation> findOverlappingCandidates(
            @Param("equipmentIds") Collection<Long> equipmentIds,
            @Param("statuses") Collection<ReservationStatus> statuses,
            @Param("windowEnd") Instant windowEnd,
            @Param("windowStart") Instant windowStart);

    boolean existsByEquipmentIdAndStatusInAndStartTimeLessThanEqualAndEndTimeGreaterThan(
            Long equipmentId,
            Collection<ReservationStatus> statuses,
            Instant startBoundary,
            Instant endBoundary);

    @Query("select reservation.equipment.id from Reservation reservation where reservation.id = :id")
    java.util.Optional<Long> findEquipmentIdById(@Param("id") Long id);

    @Query("select reservation.status from Reservation reservation where reservation.id = :id")
    java.util.Optional<ReservationStatus> findStatusById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select reservation from Reservation reservation where reservation.id = :id")
    java.util.Optional<Reservation> findByIdForUpdate(@Param("id") Long id);

    @Query("""
            select reservation.id from Reservation reservation
            where reservation.status = com.arthur.labops.reservation.ReservationStatus.PENDING
              and reservation.expiresAt <= :now
            order by reservation.id
            """)
    java.util.List<Long> findOverduePendingIds(@Param("now") Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select reservation from Reservation reservation
            where reservation.equipment.id = :equipmentId
              and reservation.status in :statuses
            order by reservation.id
            """)
    java.util.List<Reservation> findByEquipmentIdAndStatusInForUpdate(
            @Param("equipmentId") Long equipmentId,
            @Param("statuses") Collection<ReservationStatus> statuses);

    List<Reservation> findByStatusInAndEndTimeAfter(
            Collection<ReservationStatus> statuses, Instant endBoundary, Pageable pageable);

    long countByRequesterIdAndStatus(Long requesterId, ReservationStatus status);

    long countByRequesterIdAndStatusIn(Long requesterId, Collection<ReservationStatus> statuses);

    long countByStatus(ReservationStatus status);

    /** 半开区间 {@code [from, to)}：恰好在午夜开始的预约属于第二天。 */
    long countByStartTimeGreaterThanEqualAndStartTimeLessThanAndStatusIn(
            Instant from, Instant to, Collection<ReservationStatus> statuses);

    /**
     * 此刻正有已确认时段在进行中的设备。结束时间这个边界能把历史记录挡在外面，即使还
     * 积压着一批已结束但尚未完成的预约；被这类时段留在 IN_USE 状态的设备，由单独的
     * IN_USE 扫描找出来。
     */
    @Query("""
            select distinct reservation.equipment.id from Reservation reservation
            where reservation.status in :statuses
              and reservation.startTime <= :now
              and reservation.endTime > :now
            order by reservation.equipment.id
            """)
    java.util.List<Long> findEquipmentIdsWithReservationsInProgress(
            @Param("statuses") Collection<ReservationStatus> statuses,
            @Param("now") Instant now);

    /** 时段已结束的已确认预约，最早的在前，每次调用最多一页。 */
    @Query("""
            select reservation.id from Reservation reservation
            where reservation.status in :statuses
              and reservation.endTime <= :now
            order by reservation.endTime, reservation.id
            """)
    java.util.List<Long> findEndedIdsInStatus(
            @Param("statuses") Collection<ReservationStatus> statuses,
            @Param("now") Instant now,
            org.springframework.data.domain.Pageable page);

    @Query("""
            select reservation.id from Reservation reservation
            where reservation.status = com.arthur.labops.reservation.ReservationStatus.AWAITING_PAYMENT
              and reservation.paymentDeadline <= :now
            order by reservation.id
            """)
    java.util.List<Long> findOverdueAwaitingPaymentIds(@Param("now") Instant now);
}
