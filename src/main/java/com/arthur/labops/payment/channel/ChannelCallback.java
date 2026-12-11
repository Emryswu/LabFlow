package com.arthur.labops.payment.channel;

import java.time.Instant;

/**
 * 真实网关会 POST 回来的报文。
 *
 * <p>平台提供了商户幂等 key 时，{@code idempotencyKey} 标识面向渠道的那次尝试；
 * 渠道自己发起的操作则退回用渠道交易 id。这样 SUCCESS 重复投递保持幂等，同样
 * 重要的是，FAILED 结果能对应到它拒绝的那次具体尝试，而不是之后恰好是当前的那次。
 */
public record ChannelCallback(
        String orderNo,
        String idempotencyKey,
        ChannelEntryType type,
        long amountCents,
        String channelTxnId,
        String status,
        Instant occurredAt) {

    static ChannelCallback of(ChannelEntry entry, String merchantIdempotencyKey) {
        return new ChannelCallback(
                entry.orderNo(),
                merchantIdempotencyKey == null ? entry.channelTxnId() : merchantIdempotencyKey,
                entry.type(),
                entry.amountCents(),
                entry.channelTxnId(),
                entry.status(),
                entry.occurredAt());
    }

    static ChannelCallback rejected(String orderNo,
                                    ChannelEntryType type,
                                    long amountCents,
                                    String merchantIdempotencyKey,
                                    String channelTxnId,
                                    Instant occurredAt) {
        return new ChannelCallback(
                orderNo,
                merchantIdempotencyKey == null ? channelTxnId : merchantIdempotencyKey,
                type,
                amountCents,
                channelTxnId,
                "FAILED",
                occurredAt);
    }
}
