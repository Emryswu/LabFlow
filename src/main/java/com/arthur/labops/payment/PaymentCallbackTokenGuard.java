package com.arthur.labops.payment;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 在 production profile 下即使只监听回环地址也默认拒绝。
 * {@link com.arthur.labops.config.PublicBindSafety} 负责另一种情况：
 * 用默认 profile 在局域网网卡上 {@code java -jar} 启动后忘了关。
 */
@Component
public class PaymentCallbackTokenGuard {

    public PaymentCallbackTokenGuard(PaymentProperties properties, Environment environment) {
        if (environment.matchesProfiles("production")) {
            PaymentCallbackTokenValidator.requireProductionToken(properties.getCallbackToken());
        }
    }
}
