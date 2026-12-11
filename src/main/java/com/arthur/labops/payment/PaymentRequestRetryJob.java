package com.arthur.labops.payment;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.arthur.labops.payment.reconcile.PaymentDiscrepancyTicketService;

/**
 * 持续重试渠道还没接受的请求。
 *
 * <p>正是它让“已取消又已付款”的预约能够恢复。没有它，一次出站调用失败就会让预约
 * 卡在 REFUNDING，钱还在渠道那边，而对账发现不了：请求根本没送达，双方都没有
 * 退款记录，两边账是平的。
 *
 * <p>重试之所以安全，只因为每次尝试都带同一个幂等 key；否则这个任务就是重复退款
 * 生成器。
 */
@Component
public class PaymentRequestRetryJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestRetryJob.class);

    private final PaymentRequestRepository requestRepository;
    private final PaymentDispatchService dispatchService;
    private final PaymentDiscrepancyTicketService ticketService;

    public PaymentRequestRetryJob(PaymentRequestRepository requestRepository,
                                  PaymentDispatchService dispatchService,
                                  PaymentDiscrepancyTicketService ticketService) {
        this.requestRepository = requestRepository;
        this.dispatchService = dispatchService;
        this.ticketService = ticketService;
    }

    @Scheduled(fixedDelayString = "${labops.payment.outbound.retry-interval:30s}")
    public void retryDueRequests() {
        List<String> due = new ArrayList<>(requestRepository.findDueKeys(Instant.now()));
        for (String key : due) {
            try {
                dispatchService.attempt(key);
            } catch (RuntimeException exception) {
                log.warn("Retrying outbound payment request {} failed", key, exception);
            }
        }
    }

    /**
     * 为用尽重试的请求兜底补上本该已有的工单。
     *
     * <p>{@link PaymentDispatchService#attempt} 会在 ABANDONED 提交后马上生成工单，
     * 但用的是独立事务：如果那次写入失败，这条请求就永远不在 {@link #retryDueRequests()}
     * 里了，卡住的钱也没人管。按请求的差错 key 生成工单是幂等的，所以和发送路径
     * 竞争时，最坏也只是有一次插入被唯一索引拒绝。
     */
    @Scheduled(fixedDelayString = "${labops.payment.outbound.retry-interval:30s}")
    public void raiseMissingAbandonedTickets() {
        for (PaymentRequest abandoned : requestRepository.findAbandonedWithoutTicket()) {
            try {
                ticketService.raiseOutboundFailureTicket(abandoned);
            } catch (RuntimeException exception) {
                log.warn("Raising missed ticket for abandoned payment request {} failed",
                        abandoned.getIdempotencyKey(), exception);
            }
        }
    }
}
