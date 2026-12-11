package com.arthur.labops.payment;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "labops.payment")
public class PaymentProperties {

    /**
     * 已批准的预约能在 AWAITING_PAYMENT 停留多久。整个窗口期间它都占着日程上的时段，
     * 所以故意设得比审批超时短得多。
     */
    private Duration window = Duration.ofMinutes(10);

    /** 渠道调用回调接口时出示的共享密钥。 */
    private String callbackToken = "labflow-simulated-channel";

    public Duration getWindow() {
        return window;
    }

    public void setWindow(Duration window) {
        this.window = window;
    }

    public String getCallbackToken() {
        return callbackToken;
    }

    public void setCallbackToken(String callbackToken) {
        this.callbackToken = callbackToken;
    }
}
