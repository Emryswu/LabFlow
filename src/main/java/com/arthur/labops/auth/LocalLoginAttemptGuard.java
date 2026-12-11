package com.arthur.labops.auth;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.arthur.labops.common.BusinessException;

/** 两个桶的准入和结算都在同一把监视器锁下完成；密码校验本身在锁外进行。
 * 进行中的尝试和失败的尝试计入同一个上限，一次成功登录也不能抹掉别人
 * 进行中的尝试。
 */
@Component
@ConditionalOnProperty(name = "labops.login.mode", havingValue = "local", matchIfMissing = true)
public class LocalLoginAttemptGuard implements LoginAttemptThrottle {
    static final int DEFAULT_MAX_BUCKETS = 10_000;

    private final int maxPerIdentity;
    private final int maxPerIp;
    private final long windowMs;
    private final int maxBuckets;
    private final Map<String, AttemptWindow> windows = new HashMap<>();

    @Autowired
    public LocalLoginAttemptGuard(
            @Value("${labops.login.max-failures-per-identity:5}") int maxPerIdentity,
            @Value("${labops.login.max-failures-per-ip:20}") int maxPerIp,
            @Value("${labops.login.window:15m}") Duration window) {
        this(maxPerIdentity, maxPerIp, window, DEFAULT_MAX_BUCKETS);
    }

    LocalLoginAttemptGuard(int maxPerIdentity, int maxPerIp, Duration window, int maxBuckets) {
        LoginThrottleKeys.validateConfig(maxPerIdentity, maxPerIp, window);
        if (maxBuckets <= 0) {
            throw new IllegalArgumentException("maxBuckets must be positive");
        }
        this.maxPerIdentity = maxPerIdentity;
        this.maxPerIp = maxPerIp;
        this.windowMs = window.toMillis();
        this.maxBuckets = maxBuckets;
    }

    @Override
    public synchronized String beginAttempt(String clientIp, String username) {
        long now = System.currentTimeMillis();
        String ip = ipKey(clientIp);
        String identity = identityKey(clientIp, username);
        AttemptWindow ipWindow = prune(ip, now);
        AttemptWindow idWindow = prune(identity, now);
        if (count(ipWindow) >= maxPerIp || count(idWindow) >= maxPerIdentity) {
            throw limited();
        }
        int required = (ipWindow == null ? 1 : 0) + (idWindow == null ? 1 : 0);
        if (windows.size() + required > maxBuckets) {
            evictExpiredWindows(now);
            if (windows.size() + required > maxBuckets) {
                // 绝不为了放行攻击者而淘汰仍有效的失败记录或进行中的占位。
                throw limited();
            }
        }
        String attempt = UUID.randomUUID().toString();
        Hit hit = new Hit(now, true);
        windows.computeIfAbsent(ip, key -> new AttemptWindow()).hits.put(attempt, hit);
        windows.computeIfAbsent(identity, key -> new AttemptWindow()).hits.put(attempt, hit);
        return attempt;
    }

    @Override
    public synchronized void recordFailure(String clientIp, String username, String attempt) {
        long now = System.currentTimeMillis();
        fail(prune(ipKey(clientIp), now), attempt, now);
        fail(prune(identityKey(clientIp, username), now), attempt, now);
    }

    private static void fail(AttemptWindow window, String attempt, long now) {
        if (window == null) return;
        Hit hit = window.hits.get(attempt);
        if (hit != null && hit.pending()) {
            window.hits.remove(attempt);
            window.hits.put(attempt, new Hit(now, false));
        }
    }

    @Override
    public synchronized void recordSuccess(String clientIp, String username, String attempt) {
        long now = System.currentTimeMillis();
        String ip = ipKey(clientIp);
        String identity = identityKey(clientIp, username);
        AttemptWindow idWindow = prune(identity, now);
        AttemptWindow ipWindow = prune(ip, now);
        if (idWindow == null) return;
        Hit hit = idWindow.hits.get(attempt);
        if (hit == null || !hit.pending()) return;
        idWindow.hits.remove(attempt);
        idWindow.hits.values().removeIf(value -> !value.pending());
        if (ipWindow != null) {
            ipWindow.hits.remove(attempt);
            // 保持原有的成功衰减：登录成功时移除该 IP 最早的一次失败记录。
            var iterator = ipWindow.hits.values().iterator();
            while (iterator.hasNext()) {
                if (!iterator.next().pending()) {
                    iterator.remove();
                    break;
                }
            }
        }
        prune(identity, now);
        prune(ip, now);
    }

    synchronized int windowCount() {
        return windows.size();
    }

    private AttemptWindow prune(String key, long now) {
        AttemptWindow window = windows.get(key);
        if (window != null) {
            window.hits.values().removeIf(hit -> now - hit.at() > windowMs);
            if (window.hits.isEmpty()) {
                windows.remove(key);
                return null;
            }
        }
        return window;
    }

    private static int count(AttemptWindow window) {
        return window == null ? 0 : window.hits.size();
    }

    private static BusinessException limited() {
        return LoginThrottleKeys.rateLimited();
    }

    @Scheduled(fixedDelayString = "${labops.login.evict-interval:60000}")
    synchronized void evictExpiredWindows() {
        evictExpiredWindows(System.currentTimeMillis());
    }

    private void evictExpiredWindows(long now) {
        var iterator = windows.values().iterator();
        while (iterator.hasNext()) {
            AttemptWindow window = iterator.next();
            window.hits.values().removeIf(hit -> now - hit.at() > windowMs);
            if (window.hits.isEmpty()) iterator.remove();
        }
    }

    static String identityKey(String clientIp, String username) {
        return LoginThrottleKeys.identityKey(clientIp, username);
    }

    static String ipKey(String clientIp) {
        return LoginThrottleKeys.ipKey(clientIp);
    }

    private record Hit(long at, boolean pending) {}
    private static final class AttemptWindow {
        final Map<String, Hit> hits = new LinkedHashMap<>();
    }
}
