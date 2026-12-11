package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentOrderStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.payment.reconcile.ReconciliationReport;
import com.arthur.labops.payment.reconcile.ReconciliationService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderCategory;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 场景 2：部分退款。
 *
 * <p>钱退回一半。没有任何问题，对账也必须这样说：两边净额相同。陷阱在于拿订单应收的
 * 金额去和渠道持有的金额比，一旦有任何退款，两者本来就会不同，把这个也标出来的对账
 * 会让真正的问题淹没在噪音里。
 */
@SpringBootTest(properties = {
        "labops.payment.channel.callback-mode=IMMEDIATE",
        "labops.payment.channel.bill-directory=target/test-channel-bills/partial-refund"
})
@AutoConfigureMockMvc
class PartialRefundReconciliationIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 6_000L;
    private static final long PAID_CENTS = 12_000L;
    private static final long REFUNDED_CENTS = 6_000L;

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
    private ReservationRepository reservationRepository;

    @Autowired
    private ReconciliationService reconciliationService;

    @Autowired
    private FaultWorkOrderRepository workOrderRepository;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void halfRefundedOrderStillReconcilesAndRaisesNoTicket() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("PAY-HALF", HOURLY_PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 2);
        scenario.approve(reservationId);
        String orderNo = PaymentService.orderNoFor(reservationId);

        channel.charge(orderNo, PAID_CENTS);
        // 使用时间被缩短了，所以实验室通过渠道退了一半。
        channel.refund(orderNo, REFUNDED_CENTS);

        PaymentOrder order = orderRepository.findByOrderNo(orderNo).orElseThrow();
        assertThat(order.getPaidCents()).isEqualTo(PAID_CENTS);
        assertThat(order.getRefundedCents()).isEqualTo(REFUNDED_CENTS);
        assertThat(order.netCents()).isEqualTo(PAID_CENTS - REFUNDED_CENTS);
        assertThat(order.getStatus()).isEqualTo(PaymentOrderStatus.PARTIALLY_REFUNDED);
        assertThat(transactionRepository.countByOrderNo(orderNo)).isEqualTo(2L);

        // 部分退款不是取消：预约仍然有效。
        assertThat(reservationRepository.findById(reservationId).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.PAID);

        LocalDate settlementDate = LocalDate.now(ZoneOffset.UTC);
        channel.writeDailyBill(settlementDate);
        ReconciliationReport report = reconciliationService.reconcile(settlementDate);

        assertThat(report.discrepancies())
                .as("payment minus refund matches on both sides, so nothing is out of balance")
                .noneMatch(discrepancy -> discrepancy.orderNo().equals(orderNo));
        // 故意只看这个订单：所有测试类共用一个内存数据库，全局工单数断言的会是其他测试
        // 留下的数据，而不是这个场景。
        assertThat(workOrderRepository.findAll())
                .as("a balanced partial refund must not raise a discrepancy ticket")
                .filteredOn(workOrder -> workOrder.getCategory() == WorkOrderCategory.PAYMENT_DISCREPANCY)
                .noneMatch(workOrder -> workOrder.getDiscrepancyKey() != null
                        && workOrder.getDiscrepancyKey().contains(orderNo));
    }
}
