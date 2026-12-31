package com.arthur.labops.aicopilot;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Python AI Ops Copilot Sidecar 客户端配置。
 *
 * <p>默认 {@code enabled=false}，保证无 Python 进程的 CI 与离线本地环境 100% 绿灯；
 * 开启后通过 JDK 21 HttpClient 直连本地/内网 Python FastAPI 服务。
 */
@ConfigurationProperties(prefix = "labops.ai-copilot")
public class AiCopilotProperties {

    private boolean enabled = false;
    private String baseUrl = "http://127.0.0.1:18081";
    private String sharedSecret = "";
    private long connectTimeoutMs = 1500;
    private long readTimeoutMs = 6000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getSharedSecret() {
        return sharedSecret;
    }

    public void setSharedSecret(String sharedSecret) {
        this.sharedSecret = sharedSecret;
    }

    public long getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(long connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public long getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(long readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }
}
