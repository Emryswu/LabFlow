package com.arthur.labops.reservation;

public enum ReservationStatus {
    /** 已提交，等老师或管理员审批。允许存在多个重叠的申请。 */
    PENDING,
    /** 已批准且免费。免费设备的已确认状态。 */
    APPROVED,
    /**
     * 已批准但未付款。在一个短付款窗口内占着日程时段；窗口过后预约关闭，时段归还。
     */
    AWAITING_PAYMENT,
    /** 已付款并确认。收费设备上与 APPROVED 对应的状态。 */
    PAID,
    /**
     * 用户付款后取消，正在等退款回调。时段已经释放，但预约还没关闭。
     */
    REFUNDING,
    REJECTED,
    CANCELLED,
    EXPIRED,
    COMPLETED
}
