package com.arthur.labops.reservation;

import java.time.Instant;

/**
 * 与某个待审批预约重叠、且占着时段的预约，显示在待审批申请旁边，让审批人在点批准前
 * 就看到冲突。
 *
 * @param requesterName 学生查看别人的预约时为 {@code null}
 */
public record ReservationConflict(
        Long id,
        Instant startTime,
        Instant endTime,
        ReservationStatus status,
        String requesterName
) {
}
