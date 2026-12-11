package com.arthur.labops.reservation.expiry;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 延迟过期拓扑（不需要 delayed-message 插件）。
 *
 * <p>设计（O(1) 的时间桶延迟阶梯 + 级联重新入队 + 延迟撤销）：
 * <ul>
 *   <li>一组数量固定的共享桶队列（{@code {delayQueuePrefix}bucket.{bucketMs}ms}），
 *       每个队列级别的 {@code x-message-ttl} 统一等于 {@code bucketMs}，到期后死信转入
 *       共享的过期工作 exchange/队列。</li>
 *   <li>每个桶队列内 TTL 一致，消除了按消息 TTL 造成的 FIFO 队首阻塞，同时 broker 上的
 *       队列总数保持常数 {@code O(1)}。</li>
 *   <li>消息体携带目标 {@code deadlineEpochMs}。桶提前到期时，监听器检查预约状态（已有
 *       结论就延迟撤销），否则级联进入下一个更细的桶，直到 {@code now >= deadline}。</li>
 *   <li>broker 或消息丢失时，数据库补偿扫描仍然兜底。</li>
 * </ul>
 */
@Configuration
@EnableRabbit
@EnableConfigurationProperties(RabbitExpiryTopologyProperties.class)
@ConditionalOnProperty(name = "labops.reservation-expiry.mode", havingValue = "rabbit")
public class RabbitReservationExpiryConfiguration {

    public static final String LEGACY_SHARED_DELAY_QUEUE = RabbitExpiryTopologyProperties.LEGACY_SHARED_DELAY_QUEUE;
    public static final String EXPIRY_EXCHANGE = RabbitExpiryTopologyProperties.DEFAULT_EXPIRY_EXCHANGE;
    public static final String EXPIRY_ROUTING_KEY = RabbitExpiryTopologyProperties.DEFAULT_EXPIRY_ROUTING_KEY;

    @Bean
    DirectExchange reservationExpiryExchange(RabbitExpiryTopologyProperties topology) {
        return new DirectExchange(topology.getExpiryExchange(), true, false);
    }

    @Bean
    Queue reservationExpiryQueue(RabbitExpiryTopologyProperties topology) {
        return new Queue(topology.getExpiryQueue(), true);
    }

    @Bean
    Binding reservationExpiryBinding(Queue reservationExpiryQueue,
                                     DirectExchange reservationExpiryExchange,
                                     RabbitExpiryTopologyProperties topology) {
        return BindingBuilder.bind(reservationExpiryQueue)
                .to(reservationExpiryExchange)
                .with(topology.getExpiryRoutingKey());
    }
}
