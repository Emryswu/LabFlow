package com.arthur.labops.payment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Set;

/**
 * 生产环境绝不能退回到内置的模拟渠道令牌。
 * 从 Spring Security 的角度看，回调接口是不需要认证的；共享令牌是流水账和
 * 任何能访问 {@code POST /api/payments/callback} 的人之间唯一的屏障。
 */
public final class PaymentCallbackTokenValidator {

    static final int MIN_TOKEN_BYTES = 16;

    static final String DEMO_TOKEN = "labflow-simulated-channel";

    private static final Set<String> BANNED_EXACT = Set.of(
            DEMO_TOKEN,
            "change-me-callback-token",
            "REPLACE_ME_with_openssl_rand_hex_16_or_longer_token"
    );

    private PaymentCallbackTokenValidator() {
    }

    /**
     * 启用 spring profile {@code production} 时，以及进程监听非回环地址时强制检查。
     */
    public static void requireProductionToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException(
                    "Production payment callback token is missing. Set PAYMENT_CALLBACK_TOKEN in .env "
                            + "(labops.payment.callback-token) to a random value of at least "
                            + MIN_TOKEN_BYTES + " bytes.");
        }
        String trimmed = token.trim();
        int bytes = trimmed.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < MIN_TOKEN_BYTES) {
            throw new IllegalStateException(
                    "Production payment callback token is too short (" + bytes + " bytes). "
                            + "Require at least " + MIN_TOKEN_BYTES + " bytes.");
        }
        if (isPlaceholder(trimmed)) {
            throw new IllegalStateException(
                    "Production payment callback token looks like a placeholder. "
                            + "Set PAYMENT_CALLBACK_TOKEN in .env to a unique random token "
                            + "(do not use the simulated-channel default or .env.example values).");
        }
    }

    /**
     * 以恒定时间比较配置的令牌和请求头里的值。{@code String.equals} 会泄露相同
     * 前缀的长度，{@link MessageDigest#isEqual} 不会。任何一边为 null 都算不匹配：
     * {@code getBytes} 会抛 NPE，而且缺少 {@code X-Channel-Token} 不能和空的
     * 配置令牌匹配上。
     *
     * <p>配置的一侧会 trim，和 {@link #requireProductionToken} 校验前的处理完全一样。
     * 否则 {@code .env} 里带着多余尾部空格或换行的令牌能通过启动检查，然后拒绝
     * 所有回调。trim 后为空的配置令牌什么都不匹配：空请求头绝不能凭空配置通过认证。
     */
    public static boolean matchesPresentedToken(String expected, String presented) {
        if (expected == null || presented == null) {
            return false;
        }
        String configured = expected.trim();
        if (configured.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                configured.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    static boolean isPlaceholder(String token) {
        if (BANNED_EXACT.contains(token)) {
            return true;
        }
        String lower = token.toLowerCase(Locale.ROOT);
        return lower.contains("change-me")
                || lower.contains("change_me")
                || lower.contains("replace_me")
                || lower.contains("replace-me")
                || lower.contains("simulated-channel")
                || lower.contains("placeholder");
    }
}
