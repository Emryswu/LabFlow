package com.arthur.labops.workorder;

public enum WorkOrderCategory {
    /** 由人报告的真实设备故障。 */
    FAULT,
    /** 本地账和渠道账单对不上时，由对账任务生成。 */
    PAYMENT_DISCREPANCY
}
