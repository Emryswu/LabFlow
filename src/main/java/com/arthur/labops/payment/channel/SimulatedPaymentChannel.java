package com.arthur.labops.payment.channel;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import com.arthur.labops.payment.channel.SimulatedChannelProperties.CallbackMode;

/**
 * 仓库内的支付网关替身。它从不和外部系统通信：自己维护账本，决定何时触发回调，
 * 并能从账本生成 T+1 结算文件。
 *
 * <p>真实对接中所有不确定的因素在这里都是参数：回调时机（{@link CallbackMode}）、
 * 重复投递（{@link #redeliverAll()}）、投递丢失（{@link #discardPending()}）、
 * 传输失败（{@link #failNextOutbound(int)}）和渠道的最终拒绝
 * （{@link #rejectNextOutboundFinal(int)}）。后两者故意区分开：传输异常意味着结果未知，
 * 而最终拒绝明确表示钱没有动。
 *
 * <p>账本放在内存里。这是模拟器有意为之的限制：它模拟的是“渠道记得我们记不住的事”，
 * 这正是对账所需要的，而不去假装成一个会持久化的第三方。
 */
@Component
public class SimulatedPaymentChannel {

    private static final Logger log = LoggerFactory.getLogger(SimulatedPaymentChannel.class);

    private final SimulatedChannelProperties properties;
    private final ChannelCallbackSink callbackSink;
    private final TaskScheduler taskScheduler;

    private final AtomicLong sequence = new AtomicLong();
    private final AtomicInteger failNextOutbound = new AtomicInteger();
    private final AtomicInteger rejectNextOutboundFinal = new AtomicInteger();
    private final List<ChannelEntry> ledger = new ArrayList<>();
    private final Map<String, ChannelEntry> byMerchantKey = new HashMap<>();
    private final Map<String, ChannelCallback> rejectedByMerchantKey = new HashMap<>();
    private final Deque<ChannelCallback> pending = new ArrayDeque<>();
    private final List<ChannelCallback> delivered = new ArrayList<>();

    public SimulatedPaymentChannel(SimulatedChannelProperties properties,
                                   ChannelCallbackSink callbackSink,
                                   TaskScheduler taskScheduler) {
        this.properties = properties;
        this.callbackSink = callbackSink;
        this.taskScheduler = taskScheduler;
    }

    /**
     * 不带商户 key 的扣款，模拟在渠道那一端发生的操作（运营人员发起退款、付款人在渠道
     * App 里完成付款）。每次调用都是一笔独立交易，和真实情况一样。
     */
    public ChannelEntry charge(String orderNo, long amountCents) {
        return record(orderNo, ChannelEntryType.PAYMENT, amountCents, null);
    }

    public ChannelEntry refund(String orderNo, long amountCents) {
        return record(orderNo, ChannelEntryType.REFUND, amountCents, null);
    }

    /**
     * 带商户幂等 key 的扣款。再次出示同一个 key，返回之前为它创建的交易，而不会再建一笔。
     */
    public ChannelEntry charge(String orderNo, long amountCents, String merchantIdempotencyKey) {
        return record(orderNo, ChannelEntryType.PAYMENT, amountCents, merchantIdempotencyKey);
    }

    public ChannelEntry refund(String orderNo, long amountCents, String merchantIdempotencyKey) {
        return record(orderNo, ChannelEntryType.REFUND, amountCents, merchantIdempotencyKey);
    }

    /**
     * 测试接缝，模拟结果未知：平台还不知道渠道是否接受，调用就抛异常了。
     * 因此重试必须用同一个 key。
     */
    public void failNextOutbound(int count) {
        failNextOutbound.set(count);
    }

    /**
     * 测试接缝，模拟已知的最终结果。渠道为这次尝试发送 FAILED 回调，但不记任何资金条目。
     * 允许重试这个意图，但必须换一个新的面向渠道的 key，因为这个 key 已经得到最终答复。
     */
    public void rejectNextOutboundFinal(int count) {
        rejectNextOutboundFinal.set(count);
    }

    private ChannelEntry record(String orderNo, ChannelEntryType type, long amountCents,
                                String merchantIdempotencyKey) {
        if (amountCents <= 0) {
            throw new IllegalArgumentException("渠道交易金额必须为正数");
        }

        RecordedOutcome outcome = recordSynchronized(orderNo, type, amountCents, merchantIdempotencyKey);
        if (outcome.replayed()) {
            return outcome.entry();
        }
        logRecordedOutcome(type, orderNo, amountCents, outcome);
        scheduleOrDispatch(outcome.callback());
        return outcome.entry();
    }

    private synchronized RecordedOutcome recordSynchronized(String orderNo, ChannelEntryType type,
                                                            long amountCents, String merchantIdempotencyKey) {
        if (merchantIdempotencyKey != null) {
            RecordedOutcome existing = lookupExistingOutcome(merchantIdempotencyKey);
            if (existing != null) {
                return existing;
            }
        }
        if (failNextOutbound.getAndUpdate(remaining -> Math.max(0, remaining - 1)) > 0) {
            log.warn("Simulated channel transport failure {} orderNo={} (injected)", type, orderNo);
            throw new IllegalStateException("渠道暂时不可用（注入的故障）");
        }

        RecordedOutcome outcome = createOutcome(orderNo, type, amountCents, merchantIdempotencyKey, Instant.now());
        if (properties.getCallbackMode() != CallbackMode.IMMEDIATE) {
            pending.addLast(outcome.callback());
        }
        return outcome;
    }

    private RecordedOutcome lookupExistingOutcome(String merchantIdempotencyKey) {
        ChannelEntry existing = byMerchantKey.get(merchantIdempotencyKey);
        if (existing != null) {
            log.info("Simulated channel returning existing transaction for merchant key={} channelTxnId={}",
                    merchantIdempotencyKey, existing.channelTxnId());
            return RecordedOutcome.replayed(existing);
        }
        if (rejectedByMerchantKey.containsKey(merchantIdempotencyKey)) {
            log.info("Simulated channel returning existing terminal rejection for merchant key={}",
                    merchantIdempotencyKey);
            return RecordedOutcome.replayed(null);
        }
        return null;
    }

    private RecordedOutcome createOutcome(String orderNo, ChannelEntryType type, long amountCents,
                                          String merchantIdempotencyKey, Instant now) {
        String channelTxnId = "CH-" + type.name().charAt(0) + "-" + sequence.incrementAndGet();
        if (rejectNextOutboundFinal.getAndUpdate(remaining -> Math.max(0, remaining - 1)) > 0) {
            ChannelCallback callback = ChannelCallback.rejected(
                    orderNo, type, amountCents, merchantIdempotencyKey, channelTxnId, now);
            if (merchantIdempotencyKey != null) {
                rejectedByMerchantKey.put(merchantIdempotencyKey, callback);
            }
            return new RecordedOutcome(null, callback, true, false);
        }

        ChannelEntry entry = new ChannelEntry(
                channelTxnId, orderNo, type, amountCents, ChannelEntry.STATUS_SUCCESS, now);
        ledger.add(entry);
        if (merchantIdempotencyKey != null) {
            byMerchantKey.put(merchantIdempotencyKey, entry);
        }
        return new RecordedOutcome(entry, ChannelCallback.of(entry, merchantIdempotencyKey), false, false);
    }

    private static void logRecordedOutcome(ChannelEntryType type, String orderNo, long amountCents,
                                           RecordedOutcome outcome) {
        if (outcome.terminalRejection()) {
            log.info("Simulated channel terminally rejected {} orderNo={} amountCents={} channelTxnId={}",
                    type, orderNo, amountCents, outcome.callback().channelTxnId());
        } else {
            log.info("Simulated channel recorded {} orderNo={} amountCents={} channelTxnId={}",
                    type, orderNo, amountCents, outcome.entry().channelTxnId());
        }
    }

    private void scheduleOrDispatch(ChannelCallback callback) {
        switch (properties.getCallbackMode()) {
            case IMMEDIATE -> dispatch(callback);
            case DELAYED -> taskScheduler.schedule(
                    this::deliverPending, Instant.now().plus(properties.getCallbackDelay()));
            case MANUAL -> log.info("Simulated channel holding callback channelTxnId={} status={} (MANUAL mode)",
                    callback.channelTxnId(), callback.status());
        }
    }

    private record RecordedOutcome(ChannelEntry entry, ChannelCallback callback,
                                   boolean terminalRejection, boolean replayed) {
        static RecordedOutcome replayed(ChannelEntry entry) {
            return new RecordedOutcome(entry, null, false, true);
        }
    }

    /** 投递所有排队中的回调。在 {@link CallbackMode#IMMEDIATE} 下什么都不做。 */
    public int deliverPending() {
        List<ChannelCallback> batch = drainPending();
        batch.forEach(this::dispatch);
        return batch.size();
    }

    /**
     * 重放渠道已经投递过的所有回调。真实网关没及时收到确认时就会这么做。
     */
    public int redeliverAll() {
        List<ChannelCallback> replay;
        synchronized (this) {
            replay = new ArrayList<>(delivered);
        }
        replay.forEach(this::dispatch);
        return replay.size();
    }

    /**
     * 丢弃渠道已排队但还没投递的回调。成功的资金变动仍留在渠道账本里；
     * 最终拒绝本来就没有资金记录。
     */
    public int discardPending() {
        List<ChannelCallback> dropped = drainPending();
        if (!dropped.isEmpty()) {
            log.warn("Simulated channel discarded {} undelivered callback(s)", dropped.size());
        }
        return dropped.size();
    }

    private synchronized List<ChannelCallback> drainPending() {
        List<ChannelCallback> batch = new ArrayList<>(pending);
        pending.clear();
        return batch;
    }

    private void dispatch(ChannelCallback callback) {
        synchronized (this) {
            delivered.add(callback);
        }
        try {
            callbackSink.deliver(callback);
        } catch (RuntimeException exception) {
            // 真实网关不会因为我们的接口出错就回滚自己的账。如果钱动了，对账会发现缺口；
            // 如果是一次拒绝，之后的重复投递会带着同一个尝试标识。
            log.warn("Simulated channel callback delivery failed channelTxnId={} orderNo={}",
                    callback.channelTxnId(), callback.orderNo(), exception);
        }
    }

    public synchronized List<ChannelEntry> ledger() {
        return List.copyOf(ledger);
    }

    public synchronized List<ChannelEntry> entriesFor(LocalDate settlementDate) {
        Instant from = settlementDate.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = settlementDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return ledger.stream()
                .filter(entry -> !entry.occurredAt().isBefore(from) && entry.occurredAt().isBefore(to))
                .toList();
    }

    /** 写出 {@code settlementDate} 当天的 T+1 结算文件。 */
    public Path writeDailyBill(LocalDate settlementDate) {
        Path target = billPath(settlementDate);
        ChannelBillFile.write(target, entriesFor(settlementDate));
        log.info("Simulated channel wrote settlement file date={} path={}", settlementDate, target);
        return target;
    }

    public Path billPath(LocalDate settlementDate) {
        return Path.of(properties.getBillDirectory(), "channel-bill-" + settlementDate + ".csv");
    }

    /** 测试接缝：清空这个渠道的账本。应用代码从不调用。 */
    public synchronized void reset() {
        ledger.clear();
        byMerchantKey.clear();
        rejectedByMerchantKey.clear();
        pending.clear();
        delivered.clear();
        failNextOutbound.set(0);
        rejectNextOutboundFinal.set(0);
    }
}
