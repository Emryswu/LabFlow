package com.arthur.labops.payment.channel;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "labops.payment.channel")
public class SimulatedChannelProperties {

    public enum CallbackMode {
        /** 在调用线程上直接投递。结果确定，是测试的默认值。 */
        IMMEDIATE,
        /** 攒着回调，直到调用 {@code deliverPending()}。可以完整重放。 */
        MANUAL,
        /** 经过 {@link #callbackDelay} 后通过共享任务调度器投递。 */
        DELAYED
    }

    private CallbackMode callbackMode = CallbackMode.IMMEDIATE;

    private Duration callbackDelay = Duration.ofSeconds(2);

    /** T+1 结算文件的写入位置。 */
    private String billDirectory = "target/channel-bills";

    public CallbackMode getCallbackMode() {
        return callbackMode;
    }

    public void setCallbackMode(CallbackMode callbackMode) {
        this.callbackMode = callbackMode;
    }

    public Duration getCallbackDelay() {
        return callbackDelay;
    }

    public void setCallbackDelay(Duration callbackDelay) {
        this.callbackDelay = callbackDelay;
    }

    public String getBillDirectory() {
        return billDirectory;
    }

    public void setBillDirectory(String billDirectory) {
        this.billDirectory = billDirectory;
    }
}
