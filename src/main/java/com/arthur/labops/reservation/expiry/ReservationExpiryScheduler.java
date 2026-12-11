package com.arthur.labops.reservation.expiry;

import java.time.Instant;

public interface ReservationExpiryScheduler {

    void schedule(ReservationDeadlineKind kind, Long reservationId, Instant deadline);

    /**
     * 撤掉一个已经不可能有用地触发的截止任务。
     *
     * <p>没有这一步，每个已审批或已取消的预约都会让定时器一直挂到原定截止时间。触发本身
     * 是无害的（状态校验会拒绝它），但队列（或调度器的任务表）会不断堆积已知没用的
     * 工作，再加上付款窗口，堆积速度还会翻倍。
     *
     * <p>撤销是尽力而为的。它是清理，不是保证正确性的机制：让迟到的截止任务安全的，
     * 始终是触发路径上的状态校验。
     */
    void cancel(ReservationDeadlineKind kind, Long reservationId, Instant deadline);

    default void schedule(Long reservationId, Instant expiresAt) {
        schedule(ReservationDeadlineKind.APPROVAL, reservationId, expiresAt);
    }
}
