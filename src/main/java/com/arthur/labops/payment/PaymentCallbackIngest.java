package com.arthur.labops.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 渠道回调的唯一入口，不管是走 HTTP 来的，还是进程内模拟器直接送来的。
 *
 * <p>故意放在 {@link PaymentCallbackService} 的事务之外。同一个回调被重复投递并发生
 * 竞争时，流水表上的唯一索引会拒绝落败的一方，它的事务已经注定失败：被标记为
 * rollback-only 的事务没法在内部挽回。等那个事务结束后在外面捕获，才能把一次输掉的
 * 竞争变成平静的“已经记过了”，而不是一个渠道会不停重试的 500。
 */
@Service
public class PaymentCallbackIngest {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackIngest.class);

    private final PaymentCallbackService callbackService;
    private final PaymentTransactionRepository transactionRepository;

    public PaymentCallbackIngest(PaymentCallbackService callbackService,
                                 PaymentTransactionRepository transactionRepository) {
        this.callbackService = callbackService;
        this.transactionRepository = transactionRepository;
    }

    public PaymentCallbackResult ingest(PaymentCallbackRequest request) {
        try {
            return callbackService.handle(request);
        } catch (DataIntegrityViolationException violation) {
            // 并不是每个约束冲突都是重复记录。失败的事务已经回滚，现在问一下数据库
            // 到底是哪一种：如果这个 key 确实已经在了，说明别人已经记过，什么都不用做；
            // 否则就是别的写入出了问题，把它吞掉就等于对一笔没入账的钱报了成功。
            if (transactionRepository.findByIdempotencyKey(request.idempotencyKey()).isPresent()) {
                log.info("Payment callback lost the idempotency race orderNo={} idempotencyKey={}",
                        request.orderNo(), request.idempotencyKey());
                return new PaymentCallbackResult(request.orderNo(), false, null);
            }
            log.error("Payment callback failed on a constraint that is not the idempotency key orderNo={}",
                    request.orderNo(), violation);
            throw violation;
        }
    }
}
