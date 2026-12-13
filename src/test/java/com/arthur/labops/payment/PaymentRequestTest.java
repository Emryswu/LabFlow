package com.arthur.labops.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class PaymentRequestTest {

    private static final Instant NOW = Instant.parse("2026-11-27T10:00:00Z");

    @Test
    void constructorRejectsInvalidArguments() {
        assertThatThrownBy(() -> new PaymentRequest(" ", "k1", PaymentTransactionType.PAYMENT, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentRequest("LF00000001", "", PaymentTransactionType.PAYMENT, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentRequest("LF00000001", "k1", null, 100))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new PaymentRequest("LF00000001", "k1", PaymentTransactionType.PAYMENT, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentRequest("LF00000001", "k1", PaymentTransactionType.REFUND, -50))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void markFailedTruncatesErrorAppliesExponentialBackoffAndAbandonsAtMaxAttempts() {
        PaymentRequest request = new PaymentRequest(
                "LF00000001", "LF00000001:PAY", PaymentTransactionType.PAYMENT, 5_000L);
        String oversized = "e".repeat(PaymentRequest.MAX_ERROR_LENGTH + 75);

        assertThat(request.markFailed(oversized, NOW)).isFalse();
        assertThat(request.getStatus()).isEqualTo(PaymentRequestStatus.FAILED);
        assertThat(request.getAttempts()).isEqualTo(1);
        assertThat(request.getLastError()).hasSize(PaymentRequest.MAX_ERROR_LENGTH);
        assertThat(request.getNextAttemptAt()).isEqualTo(NOW.plusSeconds(5));

        assertThat(request.markFailed("err-2", NOW)).isFalse();
        assertThat(request.getNextAttemptAt()).isEqualTo(NOW.plusSeconds(10));

        for (int attempt = 3; attempt < PaymentRequest.MAX_ATTEMPTS; attempt++) {
            assertThat(request.markFailed("err-" + attempt, NOW)).isFalse();
        }
        assertThat(request.markFailed("final-err", NOW)).isTrue();
        assertThat(request.getStatus()).isEqualTo(PaymentRequestStatus.ABANDONED);
        assertThat(request.getAttempts()).isEqualTo(PaymentRequest.MAX_ATTEMPTS);
    }

    @Test
    void reopenAfterChannelRejectionIncrementsChannelKeyTruncatesAndRespectsBudget() {
        PaymentRequest request = new PaymentRequest(
                "LF00000002", "LF00000002:REF:CANCEL", PaymentTransactionType.REFUND, 2_000L);
        String oversized = "r".repeat(PaymentRequest.MAX_ERROR_LENGTH + 20);

        // 从 PENDING 开始：消耗 1 次尝试，并把 channelAttempt 推进到 1。
        assertThat(request.reopenAfterChannelRejection(oversized, NOW)).isTrue();
        assertThat(request.getStatus()).isEqualTo(PaymentRequestStatus.PENDING);
        assertThat(request.getAttempts()).isEqualTo(1);
        assertThat(request.getChannelAttempt()).isEqualTo(1);
        assertThat(request.channelKey()).isEqualTo("LF00000002:REF:CANCEL#1");
        assertThat(request.getLastError()).hasSize(PaymentRequest.MAX_ERROR_LENGTH);
        assertThat(request.getNextAttemptAt()).isEqualTo(NOW);

        // 通过 markFailed 用掉剩余尝试次数，只留 1 个名额，然后再拒绝一次。
        for (int i = 2; i < PaymentRequest.MAX_ATTEMPTS; i++) {
            assertThat(request.markFailed("transport-" + i, NOW)).isFalse();
        }
        request.markSent(); // 把 attempts 设为 MAX_ATTEMPTS
        assertThat(request.reopenAfterChannelRejection("terminal rejection", NOW)).isFalse();
        assertThat(request.getStatus()).isEqualTo(PaymentRequestStatus.ABANDONED);

        // 终态不能被重新打开。
        assertThat(request.reopenAfterChannelRejection("late", NOW)).isFalse();
    }

    @Test
    void consecutiveSynchronousRejectionsEachConsumeASeparateAttempt() {
        PaymentRequest request = new PaymentRequest(
                "LF00000003", "LF00000003:PAY", PaymentTransactionType.PAYMENT, 5_000L);
        for (int attempt = 1; attempt <= PaymentRequest.MAX_ATTEMPTS; attempt++) {
            String rejectedKey = request.channelKey();
            boolean willRetry = request.reopenAfterChannelRejection("rejected", NOW);
            assertThat(request.getAttempts()).isEqualTo(attempt);
            assertThat(request.matchesChannelKey(rejectedKey)).isFalse();
            assertThat(willRetry).isEqualTo(attempt < PaymentRequest.MAX_ATTEMPTS);
        }
        assertThat(request.getStatus()).isEqualTo(PaymentRequestStatus.ABANDONED);
    }
}
