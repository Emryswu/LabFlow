package com.arthur.labops.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRequestRepository extends JpaRepository<PaymentRequest, Long> {

    Optional<PaymentRequest> findByIdempotencyKey(String idempotencyKey);

    /**
     * 同样的查询，但持有行锁直到事务提交。
     *
     * <p>所有“读状态、据此判断、再写入”的路径都必须用这个方法。在 REPEATABLE READ 下，
     * 普通读会一直沿用自己的快照，于是像 {@link PaymentRequest#matchesChannelKey(String)}
     * 这样的校验，比对的可能是一个已被其他事务推进过的渠道尝试；而且 Hibernate 会更新
     * 所有列，过期的事务随后会把旧的 {@code channel_attempt} 写回去，覆盖新值。
     *
     * <p>在同一个持久化上下文里，要在用其他方式加载实体<em>之前</em>先拿这把锁：加锁查询
     * 会直接返回一级缓存里已有的实例而不刷新字段，那样持有锁时用的仍是过期的值。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select request from PaymentRequest request where request.idempotencyKey = :idempotencyKey")
    Optional<PaymentRequest> findByIdempotencyKeyForUpdate(@Param("idempotencyKey") String idempotencyKey);

    List<PaymentRequest> findByOrderNoOrderByIdAsc(String orderNo);

    /**
     * 一个订单的所有出站请求，加锁，按 id 排序。
     *
     * <p>回调路径要选出当前渠道 key 正是拒绝所指的那条请求，这个选择只有在读和写之间
     * 没人能推进 key 时才可靠。按 id 排序让多行加锁顺序固定，同一订单上的两个回调
     * 就不会死锁。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select request from PaymentRequest request where request.orderNo = :orderNo order by request.id")
    List<PaymentRequest> findByOrderNoForUpdateOrderByIdAsc(@Param("orderNo") String orderNo);

    /**
     * 还欠着渠道、到了该再试一次的请求。不包括 ABANDONED，它们已经有工单和人在跟。
     */
    @Query("""
            select request.idempotencyKey from PaymentRequest request
            where request.status in (
                    com.arthur.labops.payment.PaymentRequestStatus.PENDING,
                    com.arthur.labops.payment.PaymentRequestStatus.FAILED)
              and request.nextAttemptAt <= :now
            order by request.id
            """)
    List<String> findDueKeys(@Param("now") Instant now);

    /**
     * 已 ABANDONED 但还没生成出站工单的请求。
     *
     * <p>发送路径先提交 ABANDONED，再在一个独立事务里生成工单，所以两步之间失败的话，
     * 会留下一条重试扫描不再选中、也没人在看的请求。按差错 key 匹配而不是按标志位，
     * 是为了和工单服务自己的去重保持一致：因为其他原因已经停下、并且已有工单的请求
     * 共用这个 key，不会被再次选中。
     *
     * <p>找不到订单或设备的请求不在结果里：工单服务对它们只能记审计日志，而且每次扫描
     * 都会再记一遍。
     */
    @Query("""
            select request from PaymentRequest request
            where request.status = com.arthur.labops.payment.PaymentRequestStatus.ABANDONED
              and exists (
                    select 1 from PaymentOrder paymentOrder, Equipment equipment
                    where paymentOrder.orderNo = request.orderNo
                      and equipment.id = paymentOrder.equipmentId)
              and not exists (
                    select 1 from FaultWorkOrder ticket
                    where ticket.discrepancyKey = concat('outbound|', request.idempotencyKey))
            order by request.id
            """)
    List<PaymentRequest> findAbandonedWithoutTicket();
}
