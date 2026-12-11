package com.arthur.labops.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.arthur.labops.common.BusinessException;

class LoginAttemptGuardTest {

    @Test
    void rotatingUsernamesAfterIpCapDoesNotGrowBuckets() {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(5, 3, Duration.ofHours(1));
        for (int i = 0; i < 3; i++) {
            fail(guard, "203.0.113.50", "seed-" + i);
        }
        int bucketsAtCap = guard.windowCount();
        assertThat(bucketsAtCap).isEqualTo(4);

        for (int i = 0; i < 200; i++) {
            assertRateLimited(guard, "203.0.113.50", "rotate-" + i);
        }
        assertThat(guard.windowCount()).isEqualTo(bucketsAtCap);
    }

    @Test
    void identityLimitStillRejectsSameUsername() {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(3, 20, Duration.ofHours(1));
        for (int i = 0; i < 3; i++) {
            fail(guard, "203.0.113.51", "teacher");
        }
        assertRateLimited(guard, "203.0.113.51", "TEACHER");
        assertRateLimited(guard, "203.0.113.51", " teacher ");
    }

    @Test
    void ipLimitStillRejectsOtherUsernames() {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(5, 3, Duration.ofHours(1));
        for (int i = 0; i < 3; i++) {
            fail(guard, "203.0.113.52", "user-" + i);
        }
        assertRateLimited(guard, "203.0.113.52", "someone-else");
    }

    @Test
    void expiredWindowsAreDroppedAndCountingResumes() throws Exception {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(2, 2, Duration.ofMillis(80));
        fail(guard, "203.0.113.53", "student");
        fail(guard, "203.0.113.53", "other");
        assertRateLimited(guard, "203.0.113.53", "later");
        assertThat(guard.windowCount()).isGreaterThan(0);

        Thread.sleep(120);

        guard.evictExpiredWindows();
        assertThat(guard.windowCount()).isZero();
        fail(guard, "203.0.113.53", "later");
        assertThat(guard.windowCount()).isEqualTo(2);
    }

    /**
     * 单次检查不能遍历整张桶表。桶是由这个限流要防的暴力破解流量创建的，所以每次请求都
     * 清扫一遍，会恰好在攻击加剧时让每次登录都变慢。
     */
    @Test
    void singleCheckDoesNotSweepUnrelatedBuckets() throws Exception {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(5, 100, Duration.ofMillis(60));
        for (int i = 0; i < 20; i++) {
            fail(guard, "198.51.100." + i, "user-" + i);
        }
        int bucketsBefore = guard.windowCount();
        assertThat(bucketsBefore).isEqualTo(40);

        Thread.sleep(100);

        // 上面的每个桶现在都过期了。一次无关的检查只碰它读的两个 key，所以另外 40 个必须
        // 原封不动地留着。
        assertThatCode(() -> guard.beginAttempt("203.0.113.99", "someone"))
                .doesNotThrowAnyException();
        assertThat(guard.windowCount()).isEqualTo(bucketsBefore + 2);

        // 回收它们靠的是定时清扫。
        guard.evictExpiredWindows();
        assertThat(guard.windowCount()).isEqualTo(2);
    }

    @Test
    void successfulLoginRemovesIdentityAndDecaysIp() {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(3, 20, Duration.ofHours(1));
        fail(guard, "203.0.113.54", "student");
        fail(guard, "203.0.113.54", "student");
        String successful = guard.beginAttempt("203.0.113.54", "student");
        guard.recordSuccess("203.0.113.54", "student", successful);

        fail(guard, "203.0.113.54", "student");
        fail(guard, "203.0.113.54", "student");
        guard.beginAttempt("203.0.113.54", "student");
    }

    @Test
    void capacityNeverEvictsLiveAttemptsAndReclaimsExpiredBuckets() throws Exception {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(1, 2, Duration.ofHours(1), 4);
        fail(guard, "198.51.100.10", "first");
        fail(guard, "198.51.100.11", "second");
        assertRateLimited(guard, "198.51.100.12", "third");
        assertRateLimited(guard, "198.51.100.10", "first");
        assertThat(guard.windowCount()).isEqualTo(4);

        LocalLoginAttemptGuard expired = new LocalLoginAttemptGuard(1, 2, Duration.ofMillis(60), 4);
        fail(expired, "198.51.100.10", "first");
        fail(expired, "198.51.100.11", "second");
        Thread.sleep(90);
        fail(expired, "198.51.100.12", "third");
        assertThat(expired.windowCount()).isEqualTo(2);
    }

    @Test
    void inFlightAttemptsCountAndSuccessDoesNotEraseAnotherReservation() {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(2, 3, Duration.ofHours(1));
        String a = guard.beginAttempt("203.0.113.10", "student");
        String b = guard.beginAttempt("203.0.113.10", "student");
        assertRateLimited(guard, "203.0.113.10", "student");
        guard.recordSuccess("203.0.113.10", "student", a);
        String c = guard.beginAttempt("203.0.113.10", "student");
        assertRateLimited(guard, "203.0.113.10", "student");
        guard.recordFailure("203.0.113.10", "student", b);
        guard.recordFailure("203.0.113.10", "student", c);
        assertRateLimited(guard, "203.0.113.10", "student");
    }

    @Test
    void handlesNullUsernameAndRejectsInvalidConstructorConfig() {
        LocalLoginAttemptGuard guard = new LocalLoginAttemptGuard(2, 5, Duration.ofMinutes(1));
        assertThat(LoginThrottleKeys.identityKey(null, null)).isEqualTo("ip:unknown|");
        assertThatCode(() -> fail(guard, null, null)).doesNotThrowAnyException();

        assertThatThrownBy(() -> new LocalLoginAttemptGuard(0, 5, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalLoginAttemptGuard(2, 0, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalLoginAttemptGuard(2, 5, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalLoginAttemptGuard(2, 5, Duration.ofMinutes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalLoginAttemptGuard(2, 5, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void fail(LoginAttemptThrottle guard, String ip, String username) {
        String attempt = guard.beginAttempt(ip, username);
        guard.recordFailure(ip, username, attempt);
    }

    private static void assertRateLimited(LoginAttemptThrottle guard, String ip, String username) {
        assertThatThrownBy(() -> guard.beginAttempt(ip, username))
                .isInstanceOf(BusinessException.class)
                .extracting(exception -> ((BusinessException) exception).getCode())
                .isEqualTo("LOGIN_RATE_LIMITED");
    }
}
