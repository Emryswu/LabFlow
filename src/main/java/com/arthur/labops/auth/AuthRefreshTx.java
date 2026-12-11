package com.arthur.labops.auth;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.user.CurrentUserResponse;
import com.arthur.labops.user.PlatformUser;

/**
 * 刷新、登出和登录会话的令牌状态事务都放在这里。
 * {@code AuthService.login} 校验密码时不在任何事务里，避免慢吞吞的 BCrypt
 * 哈希一直占着数据库连接；只有签发会话这一步在 {@link #issueLoginSession} 的事务里跑。
 * 加锁顺序是先 family 行、再请求带来的那一行令牌；吊销同一 family 的其他令牌
 * 时持有 family 锁并用一条批量 UPDATE 完成。刷新和登出的调用方必须等这个 bean
 * 返回后才把 {@link RefreshOutcome} 映射成 HTTP 响应，这样重用检测和禁用的
 * 写入已经提交。
 */
@Service
public class AuthRefreshTx {

    private static final Logger log = LoggerFactory.getLogger(AuthRefreshTx.class);

    private final RefreshTokenRepository refreshTokenRepository;
    private final RefreshTokenFamilyRepository familyRepository;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final SecureRandom secureRandom = new SecureRandom();

    public AuthRefreshTx(
            RefreshTokenRepository refreshTokenRepository,
            RefreshTokenFamilyRepository familyRepository,
            JwtService jwtService,
            JwtProperties jwtProperties) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.familyRepository = familyRepository;
        this.jwtService = jwtService;
        this.jwtProperties = jwtProperties;
    }

    @Transactional
    public IssuedAuthSession issueLoginSession(PlatformUser user) {
        RefreshTokenFamily family = familyRepository.save(new RefreshTokenFamily(user));
        return issueInFamily(family, user, Instant.now());
    }

    @Transactional
    public RefreshOutcome refreshInTx(String rawRefreshToken) {
        LockedRefresh locked = lockPresented(rawRefreshToken);
        if (locked == null) {
            return RefreshOutcome.invalid();
        }
        Instant now = Instant.now();
        return switch (reuseDecision(locked.family(), locked.token(), now)) {
            case SKIP -> RefreshOutcome.invalid();
            case COMPROMISE -> {
                compromiseFamily(locked.family(), locked.token(), now);
                yield RefreshOutcome.reused();
            }
            case PRESENTED_STILL_ACTIVE -> rotateIfEnabled(locked.family(), locked.token(), now);
        };
    }

    @Transactional
    public RefreshOutcome terminateLiveFamilyInTx(String rawRefreshToken) {
        LockedRefresh locked = lockPresented(rawRefreshToken);
        if (locked == null) {
            return RefreshOutcome.invalid();
        }
        Instant now = Instant.now();
        return switch (reuseDecision(locked.family(), locked.token(), now)) {
            case SKIP -> RefreshOutcome.invalid();
            case COMPROMISE, PRESENTED_STILL_ACTIVE -> {
                compromiseFamily(locked.family(), locked.token(), now);
                yield RefreshOutcome.reused();
            }
        };
    }

    @Transactional
    public void logoutInTx(String rawRefreshToken) {
        Long familyId = refreshTokenRepository.findFamilyIdByTokenHash(AuthService.hashToken(rawRefreshToken.trim()))
                .orElse(null);
        if (familyId == null) {
            return;
        }
        familyRepository.findByIdForUpdate(familyId).ifPresent(family ->
                terminateFamily(family, RefreshTokenRevokeReason.LOGOUT, Instant.now()));
    }

    private LockedRefresh lockPresented(String rawRefreshToken) {
        String hash = AuthService.hashToken(rawRefreshToken.trim());
        Long familyId = refreshTokenRepository.findFamilyIdByTokenHash(hash).orElse(null);
        if (familyId == null) {
            return null;
        }
        RefreshTokenFamily family = familyRepository.findByIdForUpdate(familyId).orElse(null);
        if (family == null) {
            return null;
        }
        RefreshToken stored = refreshTokenRepository.findByTokenHashForUpdate(hash).orElse(null);
        if (stored == null || !familyId.equals(stored.getFamily().getId())) {
            return null;
        }
        return new LockedRefresh(family, stored);
    }

    private ReuseDecision reuseDecision(RefreshTokenFamily family, RefreshToken stored, Instant now) {
        if (family.isTerminal()) {
            return ReuseDecision.SKIP;
        }
        RefreshTokenRevokeReason reason = stored.getRevokeReason();
        if (reason == RefreshTokenRevokeReason.ROTATED) {
            if (refreshTokenRepository.existsActiveByFamilyId(family.getId(), now)) {
                return ReuseDecision.COMPROMISE;
            }
            return ReuseDecision.SKIP;
        }
        if (reason == RefreshTokenRevokeReason.LOGOUT
                || reason == RefreshTokenRevokeReason.USER_DISABLED
                || reason == RefreshTokenRevokeReason.REUSE) {
            return ReuseDecision.SKIP;
        }
        if (!stored.getExpiresAt().isAfter(now)) {
            return ReuseDecision.SKIP;
        }
        return ReuseDecision.PRESENTED_STILL_ACTIVE;
    }

    private RefreshOutcome rotateIfEnabled(RefreshTokenFamily family, RefreshToken stored, Instant now) {
        PlatformUser user = stored.getUser();
        if (!user.isEnabled()) {
            terminateFamily(family, RefreshTokenRevokeReason.USER_DISABLED, now);
            return RefreshOutcome.disabled();
        }
        stored.revoke(now, RefreshTokenRevokeReason.ROTATED);
        return RefreshOutcome.issued(issueInFamily(family, user, now));
    }

    private IssuedAuthSession issueInFamily(RefreshTokenFamily family, PlatformUser user, Instant now) {
        String rawRefresh = generateRefreshToken();
        Instant refreshExp = now.plus(jwtProperties.getRefreshTokenTtl());
        RefreshToken token = refreshTokenRepository.saveAndFlush(
                new RefreshToken(user, family, AuthService.hashToken(rawRefresh), refreshExp));
        family.setCurrentTokenId(token.getId());
        AuthResponse response = AuthResponse.of(
                jwtService.createAccessToken(user),
                jwtService.accessTokenTtlSeconds(),
                CurrentUserResponse.from(user));
        return new IssuedAuthSession(response, rawRefresh);
    }

    private void compromiseFamily(RefreshTokenFamily family, RefreshToken presented, Instant now) {
        Long presentedId = presented.getId();
        Long currentTokenId = family.getCurrentTokenId();
        Long userId = family.getUser().getId();
        Long familyId = family.getId();
        terminateFamily(family, RefreshTokenRevokeReason.REUSE, now);
        log.warn(
                "refresh token reused: familyId={} userId={} presentedTokenId={} currentTokenId={}",
                familyId, userId, presentedId, currentTokenId);
    }

    private void terminateFamily(RefreshTokenFamily family, RefreshTokenRevokeReason reason, Instant now) {
        if (family.isTerminal()) {
            return;
        }
        family.terminate(now, reason);
        refreshTokenRepository.revokeActiveByFamilyId(family.getId(), now, reason);
    }

    private String generateRefreshToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private enum ReuseDecision {
        SKIP,
        COMPROMISE,
        PRESENTED_STILL_ACTIVE
    }

    private record LockedRefresh(RefreshTokenFamily family, RefreshToken token) {
    }
}
