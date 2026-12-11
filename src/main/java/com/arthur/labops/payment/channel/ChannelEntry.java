package com.arthur.labops.payment.channel;

import java.time.Instant;

/**
 * 渠道自己账本上的一行。T+1 账单就是由它生成的，它的存在和本地是否成功记录了
 * 对应的回调无关。
 */
public record ChannelEntry(
        String channelTxnId,
        String orderNo,
        ChannelEntryType type,
        long amountCents,
        String status,
        Instant occurredAt) {

    public static final String STATUS_SUCCESS = "SUCCESS";
}
