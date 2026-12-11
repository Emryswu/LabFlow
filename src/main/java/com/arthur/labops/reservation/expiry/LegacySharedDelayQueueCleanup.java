package com.arthur.labops.reservation.expiry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 删除旧版按消息 TTL 设计所用的共享 FIFO 延迟队列。新的调度不会再往里发消息；
 * 否则卡在队首的消息会一直留到它们原来那个很长的 TTL 过去。待处理的行仍由
 * {@link ReservationExpiryCompensationJob} 兜底。
 */
@Component
@Order(50)
@ConditionalOnProperty(name = "labops.reservation-expiry.mode", havingValue = "rabbit")
public class LegacySharedDelayQueueCleanup implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LegacySharedDelayQueueCleanup.class);

    private final AmqpAdmin amqpAdmin;

    public LegacySharedDelayQueueCleanup(AmqpAdmin amqpAdmin) {
        this.amqpAdmin = amqpAdmin;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            boolean deleted = Boolean.TRUE.equals(
                    amqpAdmin.deleteQueue(RabbitExpiryTopologyProperties.LEGACY_SHARED_DELAY_QUEUE));
            if (deleted) {
                log.warn(
                        "Deleted legacy shared delay queue {} (replaced by per-reservation delay queues to avoid HOL blocking)",
                        RabbitExpiryTopologyProperties.LEGACY_SHARED_DELAY_QUEUE);
            }
        } catch (Exception exception) {
            log.info(
                    "Legacy delay queue {} not deleted (may already be absent): {}",
                    RabbitExpiryTopologyProperties.LEGACY_SHARED_DELAY_QUEUE,
                    exception.getMessage());
        }
        try {
            amqpAdmin.deleteExchange(RabbitExpiryTopologyProperties.LEGACY_DELAY_EXCHANGE);
        } catch (Exception ignored) {
            // exchange 可能已经不在了，对新路径没有影响
        }
    }
}
