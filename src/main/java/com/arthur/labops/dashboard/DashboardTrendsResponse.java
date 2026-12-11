package com.arthur.labops.dashboard;

import java.time.LocalDate;
import java.util.List;

/**
 * 最近 {@link DashboardService#TREND_DAYS} 天的每日计数，从早到晚排列，最后一项是今天。
 * 每个序列在 {@code days} 的每一项上都有一个值。各序列的统计范围和列表接口一样
 * 取决于调用方角色（学生只看到自己的预约和故障报修）。
 *
 * @param reservationsCreated 当天提交的预约
 * @param reservationsScheduled 当天开始、仍在日程上的预约
 *                              （{@code ReservationStatuses.SCHEDULED}）
 * @param workOrdersCreated 当天新建的工单
 * @param workOrdersResolved 当天变为 RESOLVED 的工单
 * @param paymentDiscrepanciesCreated 对账生成的差错工单；
 *                                    除管理员外都为 {@code null}
 */
public record DashboardTrendsResponse(
        List<LocalDate> days,
        List<Long> reservationsCreated,
        List<Long> reservationsScheduled,
        List<Long> workOrdersCreated,
        List<Long> workOrdersResolved,
        List<Long> paymentDiscrepanciesCreated
) {
}
