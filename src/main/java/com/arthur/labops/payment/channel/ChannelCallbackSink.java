package com.arthur.labops.payment.channel;

/**
 * 模拟渠道投递回调的目的地。保留这个接缝，让渠道永远不依赖本地流水，测试也能把
 * 投递指向一个会像真实接口那样失败的 sink。
 */
public interface ChannelCallbackSink {

    void deliver(ChannelCallback callback);
}
