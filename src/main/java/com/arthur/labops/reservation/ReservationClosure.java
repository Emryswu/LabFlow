package com.arthur.labops.reservation;

public enum ReservationClosure {
    /** 直接关闭；不涉及钱，或者钱还没动。 */
    CANCELLED,
    /** 钱已经动了：预约处于 REFUNDING，直到退款回调到达。 */
    REFUND_PENDING,
    /** 无事可做：已经关闭，或者已经在关闭途中。 */
    NOT_CLOSEABLE
}
