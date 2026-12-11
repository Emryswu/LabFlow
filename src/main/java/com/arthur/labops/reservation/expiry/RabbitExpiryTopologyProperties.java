package com.arthur.labops.reservation.expiry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 预约过期使用的 RabbitMQ 拓扑名称和固定的时间桶阶梯。测试里可以覆盖，这样队首
 * 阻塞的集成测试不会和生产环境的工作队列消费者共用。
 */
@ConfigurationProperties(prefix = "labops.reservation-expiry.rabbit")
public class RabbitExpiryTopologyProperties {

    public static final String DEFAULT_DELAY_QUEUE_PREFIX = "labops.reservation.expiry.delay.";
    public static final String DEFAULT_EXPIRY_EXCHANGE = "labops.reservation.expiry.exchange";
    public static final String DEFAULT_EXPIRY_QUEUE = "labops.reservation.expiry.queue";
    public static final String DEFAULT_EXPIRY_ROUTING_KEY = "reservation.expire";
    public static final String LEGACY_SHARED_DELAY_QUEUE = "labops.reservation.expiry.delay.queue";
    public static final String LEGACY_DELAY_EXCHANGE = "labops.reservation.expiry.delay.exchange";

    /**
     * 固定的延迟桶阶梯（毫秒），broker 上的队列总数是 O(1)，同时每个队列的 TTL 都一样
     * （不会出现 FIFO 队首阻塞）。
     */
    public static final List<Long> DEFAULT_DELAY_BUCKETS_MS = List.of(
            100L, 500L, 1_000L, 5_000L, 15_000L, 60_000L, 300_000L, 900_000L, 3_600_000L);

    private String delayQueuePrefix = DEFAULT_DELAY_QUEUE_PREFIX;
    private String expiryExchange = DEFAULT_EXPIRY_EXCHANGE;
    private String expiryQueue = DEFAULT_EXPIRY_QUEUE;
    private String expiryRoutingKey = DEFAULT_EXPIRY_ROUTING_KEY;
    private List<Long> delayBucketsMs = new ArrayList<>(DEFAULT_DELAY_BUCKETS_MS);

    public String getDelayQueuePrefix() {
        return delayQueuePrefix;
    }

    public void setDelayQueuePrefix(String delayQueuePrefix) {
        this.delayQueuePrefix = delayQueuePrefix;
    }

    public String getExpiryExchange() {
        return expiryExchange;
    }

    public void setExpiryExchange(String expiryExchange) {
        this.expiryExchange = expiryExchange;
    }

    public String getExpiryQueue() {
        return expiryQueue;
    }

    public void setExpiryQueue(String expiryQueue) {
        this.expiryQueue = expiryQueue;
    }

    public String getExpiryRoutingKey() {
        return expiryRoutingKey;
    }

    public void setExpiryRoutingKey(String expiryRoutingKey) {
        this.expiryRoutingKey = expiryRoutingKey;
    }

    public List<Long> getDelayBucketsMs() {
        return Collections.unmodifiableList(delayBucketsMs);
    }

    public void setDelayBucketsMs(List<Long> delayBucketsMs) {
        this.delayBucketsMs = normalizeBuckets(delayBucketsMs);
    }

    public String bucketQueueName(long bucketMs) {
        return delayQueuePrefix + "bucket." + bucketMs + "ms";
    }

    /**
     * 选出配置中 {@code <= remainingMs} 的最大桶；如果 {@code remainingMs} 比所有桶都小，
     * 则选最小的桶。
     */
    public long selectBucketMs(long remainingMs) {
        List<Long> buckets = delayBucketsMs;
        long selected = buckets.get(0);
        for (long bucket : buckets) {
            if (bucket <= remainingMs) {
                selected = bucket;
            } else {
                break;
            }
        }
        return selected;
    }

    private static List<Long> normalizeBuckets(List<Long> raw) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>(DEFAULT_DELAY_BUCKETS_MS);
        }
        TreeSet<Long> sorted = new TreeSet<>();
        for (Long value : raw) {
            if (value != null && value > 0) {
                sorted.add(value);
            }
        }
        return sorted.isEmpty() ? new ArrayList<>(DEFAULT_DELAY_BUCKETS_MS) : new ArrayList<>(sorted);
    }
}
