package com.arthur.labops.reservation.expiry;

/**
 * 一个已调度的预约截止属于哪一种计时。两种都走同一套延迟设施，但绝不能共用队列
 * 或取消 key，否则取消一个会悄悄撤销另一个。
 */
public enum ReservationDeadlineKind {

    /** PENDING 预约的审批超时。 */
    APPROVAL,

    /** AWAITING_PAYMENT 预约的付款窗口。 */
    PAYMENT
}
