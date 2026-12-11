package com.arthur.labops.workorder;

import java.util.EnumSet;
import java.util.Set;

public enum WorkOrderStatus {
    SUBMITTED,
    ASSIGNED,
    IN_PROGRESS,
    RESOLVED,
    CLOSED,
    CANCELLED;

    /** 表示工单仍未关闭的非终态状态。 */
    public static final Set<WorkOrderStatus> ACTIVE = Set.copyOf(EnumSet.of(
            SUBMITTED,
            ASSIGNED,
            IN_PROGRESS,
            RESOLVED));
}
