package com.arthur.labops.auth;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.arthur.labops.common.BusinessException;

/**
 * 读写刷新 cookie 的那几个接口的 CSRF 防护。
 *
 * <p>其他接口都靠 Bearer 请求头认证，浏览器不会自己带上它。login / refresh / logout
 * 不一样：刷新 cookie 会被浏览器自动带上。{@code SameSite=Lax} 能挡住跨站 POST，
 * 但它按 <em>站点</em>（可注册域名）判断，所以兄弟子域名上的页面算同站，
 * 它发的 POST 照样带 cookie。
 *
 * <ol>
 *   <li>有 {@code Sec-Fetch-Site}：只放行 {@code same-origin}（我们自己的前端）
 *       和 {@code none}（手动输入或书签打开）。页面脚本伪造不了这个头。</li>
 *   <li>没有它但有 {@code Origin}：老浏览器。跨源 POST 都会带 Origin，所以它的
 *       <em>完整</em> 源（协议、主机、端口）必须在 {@code labops.security.trusted-origins}
 *       里。{@code null} 和任何不是纯源的值都拒绝。</li>
 *   <li>两个头都没有：不是浏览器（脚本、健康检查），不构成 CSRF 途径。</li>
 * </ol>
 *
 * <p>后端没法从请求推出自己对外的源：在 BFF 后面，它看到的 Host 是 BFF 的上游地址。
 * 所以可信列表是配置项，通过 {@code TRUSTED_ORIGINS} 变量和 BFF 共用。
 * 从不参考 {@code Sec-Fetch-Mode}：BFF 里 Node 的 fetch 转发时会自己加上
 * {@code sec-fetch-mode: cors}。
 */
@Component
public class FetchMetadataGuard {

    static final String SITE_HEADER = "Sec-Fetch-Site";
    static final String ORIGIN_HEADER = "Origin";

    private final Set<String> trustedOrigins;

    public FetchMetadataGuard(@Value("${labops.security.trusted-origins}") List<String> trustedOrigins) {
        this.trustedOrigins = trustedOrigins.stream()
                .map(FetchMetadataGuard::normalise)
                .filter(Objects::nonNull)
                .collect(Collectors.toUnmodifiableSet());
    }

    public void requireSameOrigin(String secFetchSite, String origin) {
        if (secFetchSite != null && !secFetchSite.isBlank()) {
            String site = secFetchSite.trim();
            if ("same-origin".equalsIgnoreCase(site) || "none".equalsIgnoreCase(site)) {
                return;
            }
            throw blocked();
        }
        if (origin == null || origin.isBlank()) {
            return;
        }
        String normalised = normalise(origin);
        if (normalised == null || !trustedOrigins.contains(normalised)) {
            throw blocked();
        }
    }

    /**
     * 按浏览器序列化 Origin 的方式得到 {@code scheme://host[:port]}：全小写，
     * 去掉协议的默认端口。遇到 {@code null}、解析不了的值，以及带路径、查询串
     * 或凭据的值，返回 null。
     */
    static String normalise(String origin) {
        if (origin == null) {
            return null;
        }
        String value = origin.trim();
        if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
            return null;
        }
        try {
            URI uri = new URI(value);
            if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) {
                return null;
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            if (("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) {
                port = -1;
            }
            return scheme + "://" + host + (port == -1 ? "" : ":" + port);
        } catch (URISyntaxException exception) {
            return null;
        }
    }

    private static BusinessException blocked() {
        return BusinessException.forbidden(
                "CROSS_SITE_REQUEST_BLOCKED", "跨站请求已被拒绝，请从本站页面发起操作");
    }
}
