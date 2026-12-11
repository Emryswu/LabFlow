package com.arthur.labops.payment;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.arthur.labops.payment.channel.ChannelCallback;
import com.arthur.labops.payment.channel.ChannelCallbackSink;
import com.arthur.labops.payment.channel.ChannelEntryType;

/**
 * 把模拟渠道的回调送进 HTTP 接口调用的同一个服务，这样进程内投递和走网络的投递
 * 在去重和入账方式上不会出现分歧。
 *
 * <p>ingest 是延迟获取的，不是注入的。这里的资金流向是一个环：平台让渠道扣款，
 * 渠道再回调平台。在构造时把这个环接起来就是 bean 循环依赖：
 * channel → sink → ingest → callback service → dispatch → channel。
 * 等回调真正到达时再解析回调目标，符合它的本质（一个后绑定的投递地址），
 * 也让循环不进入容器，而不是打开 {@code allow-circular-references} 把它藏起来。
 */
@Component
public class LocalPaymentCallbackSink implements ChannelCallbackSink {

    private final ObjectProvider<PaymentCallbackIngest> callbackIngest;

    public LocalPaymentCallbackSink(ObjectProvider<PaymentCallbackIngest> callbackIngest) {
        this.callbackIngest = callbackIngest;
    }

    @Override
    public void deliver(ChannelCallback callback) {
        callbackIngest.getObject().ingest(new PaymentCallbackRequest(
                callback.orderNo(),
                callback.idempotencyKey(),
                callback.type() == ChannelEntryType.REFUND
                        ? PaymentTransactionType.REFUND
                        : PaymentTransactionType.PAYMENT,
                callback.amountCents(),
                callback.channelTxnId(),
                callback.status(),
                callback.occurredAt()));
    }
}
