package com.arthur.labops.payment;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class PaymentRequestQueuedEventListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestQueuedEventListener.class);

    private final PaymentDispatchService dispatchService;
    private final TaskScheduler taskScheduler;

    public PaymentRequestQueuedEventListener(PaymentDispatchService dispatchService,
                                             TaskScheduler taskScheduler) {
        this.dispatchService = dispatchService;
        this.taskScheduler = taskScheduler;
    }

    /**
     * 产生请求的事务提交后做第一次尝试。这只是比等重试任务快一点的优化：请求已经
     * 持久化了，丢掉这次尝试损失的是延迟，不是钱。
     *
     * <p>交给调度器执行而不是直接在当前线程跑，原因有两个。对支付渠道的出站调用
     * 不该占用请求线程。另外，{@code AFTER_COMMIT} 监听器运行时，刚结束的持久化
     * 上下文仍绑定在线程上：在这里开新事务会复用那个已结束的 EntityManager，一旦渠道
     * 在进程内回调、回调要写库，就会报 "no transaction is known to be in progress"。
     * 线程池里的线程是干净的。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onQueued(PaymentRequestQueuedEvent event) {
        taskScheduler.schedule(() -> {
            try {
                dispatchService.attempt(event.idempotencyKey());
            } catch (RuntimeException exception) {
                log.warn("First dispatch attempt failed key={}; leaving it to the retry job",
                        event.idempotencyKey(), exception);
            }
        }, Instant.now());
    }
}
