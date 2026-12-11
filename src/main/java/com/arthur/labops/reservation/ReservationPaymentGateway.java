package com.arthur.labops.reservation;

/**
 * 预约状态机眼中的资金这一侧。
 *
 * <p>接口在这里声明，在 {@code com.arthur.labops.payment} 里实现，这样依赖方向只有
 * payment &rarr; reservation。预约包不能在编译期依赖账务，两个服务也不能形成 Spring
 * bean 循环依赖。
 */
public interface ReservationPaymentGateway {

    /**
     * 开出预约在确认前必须结清的订单。
     *
     * @return 订单号，用于审计详情
     */
    String openOrder(Reservation reservation, long amountCents);

    /** 因付款窗口已过或用户取消，关闭一个未付款的订单。 */
    void closeUnpaidOrder(Long reservationId);

    /**
     * 请渠道退还为这个预约持有的全部金额。订单已经全额退款时，预约可以立即变为
     * CANCELLED；否则等退款回调。
     *
     * @return 有退款在途时为 true，订单已全额退款时为 false
     */
    boolean requestFullRefund(Long reservationId);
}
