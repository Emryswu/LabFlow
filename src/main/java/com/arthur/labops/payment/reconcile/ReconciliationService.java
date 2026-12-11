package com.arthur.labops.payment.reconcile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentTransaction;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.channel.ChannelBillFile;
import com.arthur.labops.payment.channel.ChannelEntry;
import com.arthur.labops.payment.channel.ChannelEntryType;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;

/**
 * 逐个订单比对渠道的 T+1 结算文件和本地流水，把每处不一致变成工单。
 *
 * <p>整个类建立在两个决定上。
 *
 * <p><strong>比什么。</strong>本地一侧是流水实际记下的各行之和，而不是订单预期应收的
 * 金额。只有在什么都没出错、也没有任何退款时两者才一致，也就是说，恰好是对账无事
 * 可做的时候。拿预期金额去比，会把每一笔正常退款都标出来，却对最要紧的情况一声
 * 不吭：渠道结算了、本地却没记下的付款，此时预期和渠道一致，恰恰因为缺的是流水本身。
 *
 * <p><strong>比哪些订单。</strong>两边的并集。只遍历本地记录，看不到只在渠道那边的
 * 条目；只遍历账单，看不到我们记了而渠道从没结算的钱。
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    /** 让每个 {@code in (...)} 列表远低于任何数据库对单条语句的上限。 */
    static final int ORDER_LOOKUP_BATCH_SIZE = 500;

    private static final Set<PaymentOrderStatus> UNSETTLED_STATUSES =
            Set.of(PaymentOrderStatus.AWAITING_PAYMENT, PaymentOrderStatus.CLOSED);

    private final SimulatedPaymentChannel channel;
    private final PaymentOrderRepository orderRepository;
    private final PaymentTransactionRepository transactionRepository;
    private final PaymentDiscrepancyTicketService ticketService;

    public ReconciliationService(SimulatedPaymentChannel channel,
                                 PaymentOrderRepository orderRepository,
                                 PaymentTransactionRepository transactionRepository,
                                 PaymentDiscrepancyTicketService ticketService) {
        this.channel = channel;
        this.orderRepository = orderRepository;
        this.transactionRepository = transactionRepository;
        this.ticketService = ticketService;
    }

    /**
     * 整体不加事务：每张工单各有自己的事务，这样一个无法对应的订单不会把已经记录的
     * 发现一起回滚。
     */
    public ReconciliationReport reconcile(LocalDate settlementDate) {
        Map<String, Long> channelNetByOrder = readChannelBill(settlementDate);
        Map<String, Long> localNetByOrder = readLocalLedger(settlementDate);

        Set<String> orderNos = new LinkedHashSet<>(channelNetByOrder.keySet());
        orderNos.addAll(localNetByOrder.keySet());
        Map<String, PaymentOrder> settledOrders = loadOrdersWhoseAmountsAgree(
                orderNos, channelNetByOrder, localNetByOrder);

        List<ReconciliationDiscrepancy> discrepancies = new ArrayList<>();
        for (String orderNo : orderNos) {
            ReconciliationDiscrepancy discrepancy = compare(
                    settlementDate,
                    orderNo,
                    channelNetByOrder.getOrDefault(orderNo, 0L),
                    localNetByOrder.getOrDefault(orderNo, 0L),
                    settledOrders.get(orderNo));
            if (discrepancy != null) {
                discrepancies.add(discrepancy);
            }
        }

        int tickets = 0;
        for (ReconciliationDiscrepancy discrepancy : discrepancies) {
            try {
                if (ticketService.raiseTicket(discrepancy)) {
                    tickets++;
                }
            } catch (DataIntegrityViolationException duplicate) {
                // discrepancy_key 上的唯一索引拒绝了同一问题的第二张工单。对账本来就要能重跑，
                // 所以并发或重复运行在这里落败是正常路径。之所以在外面而不是在工单事务里捕获，
                // 是因为被标记为 rollback-only 的事务没法在内部挽回。
                log.debug("Discrepancy ticket already recorded key={}", discrepancy.key());
            }
        }
        log.info("Reconciliation finished date={} orders={} discrepancies={} tickets={}",
                settlementDate, orderNos.size(), discrepancies.size(), tickets);
        return new ReconciliationReport(settlementDate, orderNos.size(), List.copyOf(discrepancies), tickets);
    }

    /**
     * 只有两边在一个正数金额上一致的订单，才需要读它自己那一行来检查状态。这些行
     * 提前用几条 {@code in (...)} 查询取出，所以一天有几千个订单也只需要几条语句，
     * 而不是每个订单一条。
     */
    private Map<String, PaymentOrder> loadOrdersWhoseAmountsAgree(Set<String> orderNos,
                                                                  Map<String, Long> channelNetByOrder,
                                                                  Map<String, Long> localNetByOrder) {
        List<String> wanted = new ArrayList<>();
        for (String orderNo : orderNos) {
            long channelNet = channelNetByOrder.getOrDefault(orderNo, 0L);
            if (channelNet > 0L && channelNet == localNetByOrder.getOrDefault(orderNo, 0L)) {
                wanted.add(orderNo);
            }
        }
        Map<String, PaymentOrder> byOrderNo = new HashMap<>();
        for (int from = 0; from < wanted.size(); from += ORDER_LOOKUP_BATCH_SIZE) {
            List<String> batch = wanted.subList(from, Math.min(from + ORDER_LOOKUP_BATCH_SIZE, wanted.size()));
            for (PaymentOrder order : orderRepository.findAllByOrderNoIn(batch)) {
                byOrderNo.put(order.getOrderNo(), order);
            }
        }
        return byOrderNo;
    }

    private ReconciliationDiscrepancy compare(LocalDate settlementDate, String orderNo,
                                              long channelNet, long localNet, PaymentOrder order) {
        if (channelNet != localNet) {
            DiscrepancyType type;
            String detail;
            if (localNet == 0L) {
                type = DiscrepancyType.MISSING_LOCALLY;
                detail = "渠道结算 " + channelNet + " 分，本地流水无记录";
            } else if (channelNet == 0L) {
                type = DiscrepancyType.MISSING_IN_CHANNEL;
                detail = "本地流水 " + localNet + " 分，渠道账单无记录";
            } else {
                type = DiscrepancyType.AMOUNT_MISMATCH;
                detail = "渠道净额 " + channelNet + " 分，本地净额 " + localNet + " 分";
            }
            return new ReconciliationDiscrepancy(
                    settlementDate, orderNo, type, channelNet, localNet, detail);
        }

        // 金额一致，说明钱本身没问题。但订单自己的状态仍可能和金额矛盾：流水行写成功了、
        // 汇总到订单上却失败了，就会留下一个坚称自己从没付过款的订单。
        if (order != null && channelNet > 0L && UNSETTLED_STATUSES.contains(order.getStatus())) {
            return new ReconciliationDiscrepancy(
                    settlementDate, orderNo, DiscrepancyType.STATUS_MISMATCH, channelNet, localNet,
                    "双方金额一致（" + channelNet + " 分），但本地订单状态仍为 " + order.getStatus());
        }
        return null;
    }

    private Map<String, Long> readChannelBill(LocalDate settlementDate) {
        Path billPath = channel.billPath(settlementDate);
        if (!Files.exists(billPath)) {
            billPath = channel.writeDailyBill(settlementDate);
        }
        Map<String, Long> netByOrder = new LinkedHashMap<>();
        for (ChannelEntry entry : ChannelBillFile.read(billPath)) {
            long signed = entry.type() == ChannelEntryType.REFUND ? -entry.amountCents() : entry.amountCents();
            netByOrder.merge(entry.orderNo(), signed, Long::sum);
        }
        return netByOrder;
    }

    /**
     * 本地记录按渠道所说的资金变动时间分桶，而不是按我们写入的时间，否则午夜之后
     * 才到的回调会落到和它要匹配的账单行不同的那一天。
     */
    private Map<String, Long> readLocalLedger(LocalDate settlementDate) {
        Instant from = settlementDate.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = settlementDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Map<String, Long> netByOrder = new LinkedHashMap<>();
        for (PaymentTransaction transaction : transactionRepository.findByOccurredAtWindow(from, to)) {
            netByOrder.merge(transaction.getOrderNo(), transaction.signedCents(), Long::sum);
        }
        return netByOrder;
    }
}
