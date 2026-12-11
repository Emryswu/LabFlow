package com.arthur.labops.reservation.expiry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 通过<strong>O(1) 的固定时间桶延迟阶梯</strong>调度预约截止，用队列级 TTL + 死信转入
 * 共享的过期工作队列。
 *
 * <p>不同于每个预约一个私有队列（broker 上 O(N) 个队列），也不同于单个 FIFO 队列配合
 * 按消息过期（队首阻塞），每个固定桶队列里的消息共享同一个 {@code x-message-ttl}。
 * 消息体携带目标 epoch 毫秒，消费者据此级联完成多段延迟，并延迟丢弃已有结论的截止任务。
 */
@Component
@ConditionalOnProperty(name = "labops.reservation-expiry.mode", havingValue = "rabbit")
public class RabbitReservationExpiryScheduler implements ReservationExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(RabbitReservationExpiryScheduler.class);

    private final AmqpAdmin amqpAdmin;
    private final RabbitTemplate rabbitTemplate;
    private final RabbitExpiryTopologyProperties topology;
    private final Clock clock;

    @Autowired
    public RabbitReservationExpiryScheduler(AmqpAdmin amqpAdmin,
                                            RabbitTemplate rabbitTemplate,
                                            RabbitExpiryTopologyProperties topology) {
        this(amqpAdmin, rabbitTemplate, topology, Clock.systemUTC());
    }

    RabbitReservationExpiryScheduler(AmqpAdmin amqpAdmin,
                                     RabbitTemplate rabbitTemplate,
                                     RabbitExpiryTopologyProperties topology,
                                     Clock clock) {
        this.amqpAdmin = amqpAdmin;
        this.rabbitTemplate = rabbitTemplate;
        this.topology = topology;
        this.clock = clock;
    }

    @Override
    public void schedule(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        String body = ReservationDeadlinePayload.encode(kind, reservationId, deadline);
        if (deadline == null) {
            publishImmediate(kind, reservationId, null, body);
            return;
        }
        long remainingMs = Duration.between(clock.instant(), deadline).toMillis();
        if (remainingMs <= 0L) {
            publishImmediate(kind, reservationId, deadline, body);
            return;
        }

        long bucketMs = topology.selectBucketMs(remainingMs);
        String bucketQueue = topology.bucketQueueName(bucketMs);
        ensureBucketDeclared(bucketQueue, bucketMs);

        // 默认 exchange 直接路由到共享的固定 TTL 桶队列。
        rabbitTemplate.convertAndSend("", bucketQueue, body);
        log.info(
                "RabbitMQ deadline scheduled kind={} reservationId={} remainingMs={} bucketMs={} deadline={} bucketQueue={} dlx={}",
                kind,
                reservationId,
                remainingMs,
                bucketMs,
                deadline,
                bucketQueue,
                topology.getExpiryExchange());
    }

    /**
     * 在共享 O(1) 桶拓扑下是一个轻量的空操作。
     *
     * <p>共享桶队列绝不能因为单个取消而删除。已有结论的预约会在下一次跳桶时（重新调度前）
     * 被延迟丢弃，最终触发时仍有实体状态检查把关。
     */
    @Override
    public void cancel(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        log.debug("Lazy-disarm no-op for shared bucket deadline kind={} reservationId={} deadline={}",
                kind, reservationId, deadline);
    }

    private void publishImmediate(ReservationDeadlineKind kind, Long reservationId, Instant deadline, String body) {
        rabbitTemplate.convertAndSend(topology.getExpiryExchange(), topology.getExpiryRoutingKey(), body);
        log.info("RabbitMQ deadline already due, routed immediately kind={} reservationId={} deadline={} exchange={} routingKey={}",
                kind, reservationId, deadline, topology.getExpiryExchange(), topology.getExpiryRoutingKey());
    }

    private void ensureBucketDeclared(String queueName, long bucketMs) {
        // 进程内的声明缓存证明不了 broker 在重启、替换或被管理员删除后还有这个队列。
        // 声明队列是幂等的；每条消息路由前都先声明一次。
        Map<String, Object> args = new HashMap<>();
        args.put("x-message-ttl", bucketMs);
        args.put("x-dead-letter-exchange", topology.getExpiryExchange());
        args.put("x-dead-letter-routing-key", topology.getExpiryRoutingKey());
        Queue queue = new Queue(queueName, true, false, false, args);
        amqpAdmin.declareQueue(queue);
    }
}
