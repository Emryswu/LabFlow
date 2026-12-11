package com.arthur.labops.auth;

/**
 * 已提交的刷新令牌事务的结果。{@link AuthService} 在事务返回<em>之后</em>
 * 才把它映射成 HTTP 响应，这样重用触发的吊销不会随 {@code BusinessException} 一起回滚。
 */
public record RefreshOutcome(Kind kind, IssuedAuthSession session) {

    public enum Kind {
        ISSUED,
        REUSED,
        INVALID,
        DISABLED
    }

    static RefreshOutcome issued(IssuedAuthSession session) {
        return new RefreshOutcome(Kind.ISSUED, session);
    }

    static RefreshOutcome reused() {
        return new RefreshOutcome(Kind.REUSED, null);
    }

    static RefreshOutcome invalid() {
        return new RefreshOutcome(Kind.INVALID, null);
    }

    static RefreshOutcome disabled() {
        return new RefreshOutcome(Kind.DISABLED, null);
    }
}
