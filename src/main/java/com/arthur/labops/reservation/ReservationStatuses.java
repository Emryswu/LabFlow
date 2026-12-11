package com.arthur.labops.reservation;

import java.util.EnumSet;
import java.util.Set;

/**
 * 平台其他地方判断时用到的状态分组。
 *
 * <p>它们以前是 {@code ReservationService} 里的私有常量，但加入支付状态后，同样三个问题
 * 在四个地方都要用到（配额、日程占用、设备状态、报废校验）。每个分组只留一份，
 * 答案就不会各自跑偏。
 */
public final class ReservationStatuses {

    /**
     * 计入每个用户的配额：所有还没关闭的预约。REFUNDING 虽然已经不占时段，但也在其中，
     * 因为在退款到账之前，这个预约仍有未了结的义务。
     */
    public static final Set<ReservationStatus> QUOTA = Set.copyOf(EnumSet.of(
            ReservationStatus.PENDING,
            ReservationStatus.APPROVED,
            ReservationStatus.AWAITING_PAYMENT,
            ReservationStatus.PAID,
            ReservationStatus.REFUNDING));

    /**
     * 占着日程时段。重叠的 PENDING 申请仍可以共存，因为真正锁定时段的是审批。
     *
     * <p>AWAITING_PAYMENT 有意放在这里：已批准但未付款的预约会挡住这个时段，这正是它的
     * 窗口要短、超时必须归还时段的原因。REFUNDING 不在其中：用户已经取消了，为了等一笔
     * 异步退款结清而一直扣着设备，等于让所有人为渠道的延迟买单。
     */
    public static final Set<ReservationStatus> OCCUPIED = Set.copyOf(EnumSet.of(
            ReservationStatus.APPROVED,
            ReservationStatus.AWAITING_PAYMENT,
            ReservationStatus.PAID));

    /** 当前已确认正在使用：把设备推到 IN_USE 的就是这些。 */
    public static final Set<ReservationStatus> CONFIRMED = Set.copyOf(EnumSet.of(
            ReservationStatus.APPROVED,
            ReservationStatus.PAID));

    /**
     * 在某天算作“在日程上”：还在等审批、占着时段，或已经用过。被驳回、取消、过期和
     * 退款中的申请都不在日程上，所以看板不统计它们。基于 {@link #OCCUPIED} 构建，
     * 以后新增占位状态时这里会自动包含，不用再改一处。
     */
    public static final Set<ReservationStatus> SCHEDULED;

    static {
        EnumSet<ReservationStatus> scheduled = EnumSet.copyOf(OCCUPIED);
        scheduled.add(ReservationStatus.PENDING);
        scheduled.add(ReservationStatus.COMPLETED);
        SCHEDULED = Set.copyOf(scheduled);
    }

    /**
     * 学生看板上显示的进行中预约：等审批、已确认或待付款（不含 REFUNDING，它已经取消了）。
     */
    public static final Set<ReservationStatus> ACTIVE_BY_USER = Set.copyOf(EnumSet.of(
            ReservationStatus.PENDING,
            ReservationStatus.APPROVED,
            ReservationStatus.AWAITING_PAYMENT,
            ReservationStatus.PAID));

    /** 会阻止设备报废。成员和 {@link #QUOTA} 相同，只是问的问题不同。 */
    public static final Set<ReservationStatus> OPEN = QUOTA;

    private ReservationStatuses() {
    }
}
