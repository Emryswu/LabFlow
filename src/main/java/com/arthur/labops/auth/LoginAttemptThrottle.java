package com.arthur.labops.auth;

/**
 * 登录防暴力破解限流的抽象，支持本地内存滑动窗口和分布式 Redis Lua 滑动窗口两种实现。
 */
public interface LoginAttemptThrottle {

    /** 原子地检查两个窗口，并为一次进行中的尝试占位。 */
    String beginAttempt(String clientIp, String username);

    void recordFailure(String clientIp, String username, String attempt);

    void recordSuccess(String clientIp, String username, String attempt);
}
