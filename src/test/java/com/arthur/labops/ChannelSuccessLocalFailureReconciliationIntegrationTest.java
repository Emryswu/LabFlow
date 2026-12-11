package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.payment.reconcile.DiscrepancyType;
import com.arthur.labops.payment.reconcile.ReconciliationDiscrepancy;
import com.arthur.labops.payment.reconcile.ReconciliationReport;
import com.arthur.labops.payment.reconcile.ReconciliationService;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderCategory;
import com.arthur.labops.workorder.WorkOrderStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 场景 3：渠道收了钱，本地却从没记下。
 *
 * <p>回调先排队然后被丢弃，从外面看，这就是本地写入失败或投递一直没到达的样子：
 * 渠道账上有这笔付款，我们的账上没有。请求路径上没有任何东西能发现它，因为根本
 * 没有请求。只有 T+1 对比能找到它，而且必须看流水实际记下了什么，而不是订单预期
 * 应收多少，因为这里两者恰好一致。
 */
@SpringBootTest(properties = {
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/local-failure"
})
@AutoConfigureMockMvc
class ChannelSuccessLocalFailureReconciliationIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 6_000L;
    private static final long CHARGED_CENTS = 12_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatedPaymentChannel channel;

    @Autowired
    private PaymentOrderRepository orderRepository;

    @Autowired
    private PaymentTransactionRepository transactionRepository;

    @Autowired
    private ReconciliationService reconciliationService;

    @Autowired
    private FaultWorkOrderRepository workOrderRepository;

    @Autowired
    private EquipmentRepository equipmentRepository;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void channelSettledPaymentMissingFromLocalLedgerRaisesDiscrepancyTicket() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-LOST", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 2);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        channel.charge(orderNo, CHARGED_CENTS);
        assertThat(channel.discardPending())
                .as("the callback is queued and then lost, exactly once")
                .isEqualTo(1);

        assertThat(transactionRepository.countByOrderNo(orderNo))
                .as("nothing reached the local ledger")
                .isZero();
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(PaymentOrderStatus.AWAITING_PAYMENT);
        assertThat(channel.ledger())
                .as("the channel still has the payment on its books")
                .anyMatch(entry -> entry.orderNo().equals(orderNo) && entry.amountCents() == CHARGED_CENTS);

        LocalDate settlementDate = LocalDate.now(ZoneOffset.UTC);
        channel.writeDailyBill(settlementDate);
        ReconciliationReport report = reconciliationService.reconcile(settlementDate);

        List<ReconciliationDiscrepancy> forOrder = report.discrepancies().stream()
                .filter(discrepancy -> discrepancy.orderNo().equals(orderNo))
                .toList();
        assertThat(forOrder).hasSize(1);
        assertThat(forOrder.get(0).type()).isEqualTo(DiscrepancyType.MISSING_LOCALLY);
        assertThat(forOrder.get(0).channelNetCents()).isEqualTo(CHARGED_CENTS);
        assertThat(forOrder.get(0).localNetCents()).isZero();

        List<FaultWorkOrder> tickets = workOrderRepository.findAll().stream()
                .filter(workOrder -> workOrder.getCategory() == WorkOrderCategory.PAYMENT_DISCREPANCY)
                .filter(workOrder -> workOrder.getEquipment().getId().equals(equipmentId))
                .toList();
        assertThat(tickets).hasSize(1);
        FaultWorkOrder ticket = tickets.get(0);
        assertThat(ticket.getStatus()).isEqualTo(WorkOrderStatus.SUBMITTED);
        assertThat(ticket.getDiscrepancyKey()).isEqualTo(forOrder.get(0).key());
        assertThat(ticket.getDescription()).contains(String.valueOf(CHARGED_CENTS));

        // 账务出问题和硬件没有任何关系。
        assertThat(ticket.isEquipmentTakenOffline()).isFalse();
        assertThat(equipmentRepository.findById(equipmentId).orElseThrow().getStatus())
                .isNotEqualTo(EquipmentStatus.MAINTENANCE);

        // 同一天重跑是预期内的运维操作，不能为同一个问题再堆出第二张工单。
        reconciliationService.reconcile(settlementDate);
        assertThat(workOrderRepository.findAll().stream()
                .filter(workOrder -> workOrder.getCategory() == WorkOrderCategory.PAYMENT_DISCREPANCY)
                .filter(workOrder -> workOrder.getEquipment().getId().equals(equipmentId))
                .count())
                .isEqualTo(1L);

        // 支付差错不能挡住别人报告真实故障。
        assertThat(workOrderRepository.existsByEquipmentIdAndCategoryAndStatusIn(
                equipmentId, WorkOrderCategory.FAULT, EnumSet.allOf(WorkOrderStatus.class)))
                .isFalse();
    }
}
