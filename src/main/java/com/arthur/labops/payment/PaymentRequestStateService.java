package com.arthur.labops.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 在一个新事务里写入一次出站发送尝试的结果。
 *
 * <p>渠道调用本身执行时没有打开数据库事务。完成写入以实际发出的渠道 key 为条件：
 * 同步回调可能在 #0 调用返回之前就拒绝了 #0 并把请求推进到 #1，这时 #0 不能再把
 * 更新的状态覆盖成 SENT 或 FAILED。
 *
 * <p>这个条件只有在行锁下才有意义。普通读会沿用自己的 REPEATABLE READ 快照，key
 * 校验比对的可能是已被其他事务推进过的渠道尝试，而 Hibernate 发出的整行 UPDATE
 * 会把旧的 {@code channel_attempt} 写回去：请求被结成 SENT，从此退出重试扫描。
 */
@Service
public class PaymentRequestStateService {

    private final PaymentRequestRepository requestRepository;

    public PaymentRequestStateService(PaymentRequestRepository requestRepository) {
        this.requestRepository = requestRepository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markSent(String idempotencyKey, String expectedChannelKey) {
        PaymentRequest request = requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey).orElse(null);
        if (request == null || request.isSettled() || !request.matchesChannelKey(expectedChannelKey)) {
            return false;
        }
        request.markSent();
        return true;
    }

    /** @return 意图仍待发送且现在已被放弃时为 true */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markObsolete(String idempotencyKey) {
        return requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey)
                .map(PaymentRequest::markObsolete)
                .orElse(false);
    }

    /** @return 这次失败用尽了重试预算时返回该请求，否则返回 null */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentRequest markFailed(String idempotencyKey, String expectedChannelKey, String error) {
        PaymentRequest request = requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey).orElse(null);
        if (request == null || request.isSettled() || !request.matchesChannelKey(expectedChannelKey)) {
            return null;
        }
        return request.markFailed(error) ? request : null;
    }
}
