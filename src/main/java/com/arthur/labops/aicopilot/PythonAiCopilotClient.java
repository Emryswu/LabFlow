package com.arthur.labops.aicopilot;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.arthur.labops.common.BusinessException;
import com.arthur.labops.user.PlatformUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 零新增依赖的 Python AI Ops Copilot Sidecar HTTP 客户端。
 *
 * <p>设计要点：
 * <ul>
 *   <li>使用 JDK 21 原生 {@link HttpClient} 与 Spring 注入的 {@link ObjectMapper}；</li>
 *   <li>自定义 {@code NO_PROXY} {@link ProxySelector}，彻底绕过本机/环境变量代理直连回环地址；</li>
 *   <li>自动通过 Header 透传经 Spring Security 校验后的真实登录用户与角色，绝不信任前端传入身份；</li>
 *   <li>未启用、连接失败或超时时优雅返回 HTTP 503，绝不泄露堆栈或影响主交易链路。</li>
 * </ul>
 */
@Component
public class PythonAiCopilotClient {

    private static final Logger log = LoggerFactory.getLogger(PythonAiCopilotClient.class);

    static final String HEADER_SERVICE_SECRET = "X-LabFlow-Service-Secret";
    static final String HEADER_USER_ID = "X-LabFlow-User-Id";
    static final String HEADER_ROLE = "X-LabFlow-Role";
    static final String HEADER_USERNAME = "X-LabFlow-Username";
    static final String HEADER_DISPLAY_NAME = "X-LabFlow-Display-Name";

    private static final ProxySelector DIRECT_NO_PROXY = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
            // 直连模式无需代理回退
        }
    };

    private final AiCopilotProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public PythonAiCopilotClient(AiCopilotProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(100L, properties.getConnectTimeoutMs())))
                .proxy(DIRECT_NO_PROXY)
                .build();
    }

    public void ensureEnabled() {
        if (!properties.isEnabled()) {
            throw BusinessException.serviceUnavailable(
                    "AI_COPILOT_DISABLED",
                    "AI Copilot Sidecar 未启用（请配置 labops.ai-copilot.enabled=true 并启动 Python 服务）");
        }
        if (properties.getSharedSecret() == null || properties.getSharedSecret().isBlank()) {
            throw BusinessException.serviceUnavailable(
                    "AI_COPILOT_SERVICE_AUTH_UNCONFIGURED",
                    "AI Copilot sidecar service authentication is not configured");
        }
    }

    public JsonNode postJson(String path, PlatformUser actor, Object payload) {
        ensureEnabled();

        URI targetUri = resolveUri(path);
        String bodyJson = serializePayload(payload);

        HttpRequest request = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofMillis(Math.max(200L, properties.getReadTimeoutMs())))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(HEADER_SERVICE_SECRET, properties.getSharedSecret().trim())
                .header(HEADER_USER_ID, String.valueOf(actor.getId()))
                .header(HEADER_ROLE, actor.getRole().name())
                .header(HEADER_USERNAME, actor.getUsername())
                .header(HEADER_DISPLAY_NAME, encodeHeaderValue(actor.getDisplayName()))
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while calling Python AI Copilot at {}", targetUri);
            throw BusinessException.serviceUnavailable(
                    "AI_COPILOT_UNAVAILABLE",
                    "AI Copilot Sidecar 请求被中断，请稍后重试");
        } catch (IOException ioEx) {
            log.warn("Python AI Copilot unreachable at {}: {}", targetUri, ioEx.getMessage());
            throw BusinessException.serviceUnavailable(
                    "AI_COPILOT_UNAVAILABLE",
                    "AI Copilot Sidecar 服务暂不可达或响应超时，主业务预约与工单功能不受影响");
        }

        int statusCode = response.statusCode();
        String responseBody = response.body();
        if (statusCode >= 200 && statusCode < 300) {
            return parseJson(responseBody, targetUri);
        }

        throw mapErrorResponse(statusCode, responseBody, targetUri);
    }

    private URI resolveUri(String path) {
        String base = properties.getBaseUrl() == null ? "http://127.0.0.1:18081" : properties.getBaseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        return URI.create(base + normalizedPath);
    }

    private String serializePayload(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (IOException ex) {
            throw new IllegalStateException("序列化 AI Copilot 请求体失败", ex);
        }
    }

    private JsonNode parseJson(String body, URI targetUri) {
        try {
            return objectMapper.readTree(body);
        } catch (IOException ex) {
            log.warn("Invalid JSON response from Python AI Copilot at {}", targetUri, ex);
            throw BusinessException.serviceUnavailable(
                    "AI_COPILOT_BAD_GATEWAY",
                    "AI Copilot Sidecar 返回了无法解析的响应格式");
        }
    }

    private BusinessException mapErrorResponse(int statusCode, String responseBody, URI targetUri) {
        String remoteMessage = extractRemoteMessage(responseBody);
        log.warn("Python AI Copilot at {} returned HTTP {}: {}", targetUri, statusCode, remoteMessage);

        if (statusCode == 403) {
            return BusinessException.forbidden(
                    "AI_COPILOT_FORBIDDEN",
                    remoteMessage != null ? remoteMessage : "当前角色无权执行该 AI 运维分析");
        }
        if (statusCode == 400 || statusCode == 422) {
            return BusinessException.badRequest(
                    "AI_COPILOT_INVALID_REQUEST",
                    remoteMessage != null ? remoteMessage : "AI Copilot 请求参数校验未通过");
        }
        if (statusCode == 409) {
            return BusinessException.conflict(
                    "AI_COPILOT_CONFLICT",
                    remoteMessage != null ? remoteMessage : "AI Copilot 检测到业务规则冲突");
        }
        return BusinessException.serviceUnavailable(
                "AI_COPILOT_UPSTREAM_ERROR",
                "AI Copilot Sidecar 暂时无法完成计算（HTTP " + statusCode + "），请稍后重试");
    }

    private String extractRemoteMessage(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(responseBody);
            if (node.hasNonNull("message")) {
                return node.get("message").asText();
            }
            if (node.has("detail")) {
                JsonNode detail = node.get("detail");
                if (detail.isObject() && detail.hasNonNull("message")) {
                    return detail.get("message").asText();
                }
                if (detail.isTextual()) {
                    return detail.asText();
                }
            }
        } catch (IOException ignored) {
            // 非 JSON 错误体直接走默认提示
        }
        return null;
    }

    private static String encodeHeaderValue(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
