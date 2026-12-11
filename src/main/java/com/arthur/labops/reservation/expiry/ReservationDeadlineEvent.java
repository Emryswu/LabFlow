package com.arthur.labops.reservation.expiry;

import java.time.Instant;

/**
 * 在预约事务内发布，提交后才处理。
 *
 * <p>提交后再设置定时，才能保证回滚了的预约不会留下定时器；提交后再撤销则是它的
 * 镜像：一次没提交成功的取消，不能删掉一个仍然有效的截止任务。
 */
public record ReservationDeadlineEvent(
        ReservationDeadlineKind kind,
        Long reservationId,
        Instant deadline,
        Action action) {

    public enum Action {
        ARM,
        DISARM
    }

    public static ReservationDeadlineEvent arm(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        return new ReservationDeadlineEvent(kind, reservationId, deadline, Action.ARM);
    }

    public static ReservationDeadlineEvent disarm(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        return new ReservationDeadlineEvent(kind, reservationId, deadline, Action.DISARM);
    }
}
