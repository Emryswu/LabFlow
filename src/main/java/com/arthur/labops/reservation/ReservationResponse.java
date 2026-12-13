package com.arthur.labops.reservation;

import java.time.Instant;
import java.util.List;

public record ReservationResponse(
        Long id,
        Long equipmentId,
        Long requesterId,
        String requesterName,
        String purpose,
        Instant startTime,
        Instant endTime,
        ReservationStatus status,
        Instant createdAt,
        Instant expiresAt,
        Instant paymentDeadline,
        /**
         * 只对 PENDING 预约有值，且只由列表接口填充：这个申请与之重叠的占位预约。
         * 非空表示现在批准会被以 RESERVATION_CONFLICT 拒绝。
         */
        List<ReservationConflict> conflictsWith
) {
    public static ReservationResponse from(Reservation reservation) {
        return from(reservation, List.of());
    }

    static ReservationResponse from(Reservation reservation, List<ReservationConflict> conflictsWith) {
        return new ReservationResponse(
                reservation.getId(),
                reservation.getEquipment().getId(),
                reservation.getRequesterId(),
                reservation.getRequesterName(),
                reservation.getPurpose(),
                reservation.getStartTime(),
                reservation.getEndTime(),
                reservation.getStatus(),
                reservation.getCreatedAt(),
                reservation.getExpiresAt(),
                reservation.getPaymentDeadline(),
                conflictsWith);
    }
}
