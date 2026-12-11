package com.arthur.labops.payment.reconcile;

import java.time.LocalDate;

public record ReconciliationDiscrepancy(
        LocalDate settlementDate,
        String orderNo,
        DiscrepancyType type,
        long channelNetCents,
        long localNetCents,
        String detail) {

    /**
     * 这条差错的稳定标识，让重跑时发现的同一处不一致对应到同一张工单，而不是新开一张。
     */
    public String key() {
        return settlementDate + "|" + orderNo + "|" + type.name();
    }

    public long deltaCents() {
        return channelNetCents - localNetCents;
    }
}
