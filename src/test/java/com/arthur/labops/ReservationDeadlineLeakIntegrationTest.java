package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.reservation.expiry.LocalReservationExpiryScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 截止任务不能比它所属的预约活得更久。
 *
 * <p>以前取消预约后，审批定时器会一直挂到原定时间。触发本身无害（状态校验会拒绝），
 * 但调度器队列随着所有曾经创建的预约增长，而不只是仍在进行的那些，加上付款窗口后
 * 每个预约还会再多一个定时器。
 *
 * <p>测的是每次调用前后的增量而不是绝对数量：调度器是单例，和这个上下文里的其他
 * 测试共用。
 */
@SpringBootTest(properties = {
        "labops.payment.window=30m",
        "labops.reservation-approval-timeout=30m",
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.channel.bill-directory=target/test-channel-bills/deadline-leak"
})
@AutoConfigureMockMvc
class ReservationDeadlineLeakIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 4_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatedPaymentChannel channel;

    @Autowired
    private LocalReservationExpiryScheduler scheduler;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void cancellingAPendingReservationDropsItsApprovalDeadline() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("DL-PENDING", 0L);

        int before = scheduler.armedCount();
        Long reservationId = scenario.createReservation(equipmentId, 1);
        assertThat(scheduler.armedCount() - before)
                .as("creating a reservation arms its approval deadline")
                .isEqualTo(1);

        scenario.cancelAsStudent(reservationId);
        assertThat(scheduler.armedCount())
                .as("cancelling must take the approval deadline with it")
                .isEqualTo(before);
    }

    @Test
    void approvingSwapsTheApprovalDeadlineForThePaymentWindowRatherThanAddingToIt() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("DL-APPROVE", HOURLY_PRICE_CENTS);

        int before = scheduler.armedCount();
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);

        assertThat(scheduler.armedCount() - before)
                .as("a reservation awaiting payment holds one deadline, not two")
                .isEqualTo(1);

        // 付款也会让付款窗口有结论。
        channel.charge(PaymentService.orderNoFor(reservationId), HOURLY_PRICE_CENTS);
        channel.deliverPending();

        assertThat(scheduler.armedCount())
                .as("a paid reservation has nothing left to wait for")
                .isEqualTo(before);
    }

    @Test
    void cancellingWhileAwaitingPaymentDropsThePaymentWindow() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("DL-UNPAID", HOURLY_PRICE_CENTS);

        int before = scheduler.armedCount();
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        assertThat(scheduler.armedCount() - before).isEqualTo(1);

        assertThat(scenario.cancelAsStudent(reservationId).get("status")).isEqualTo("CANCELLED");
        assertThat(scheduler.armedCount())
                .as("an abandoned checkout must not leave its window armed")
                .isEqualTo(before);
    }

    /**
     * 批准一个免费预约不会开订单，也就没有付款窗口，但它仍要释放刚刚用掉的审批截止任务。
     */
    @Test
    void approvingAFreeReservationLeavesNoDeadlineBehind() throws Exception {
        Long equipmentId = scenario.createPricedEquipment("DL-FREE", 0L);

        int before = scheduler.armedCount();
        Long reservationId = scenario.createReservation(equipmentId, 1);
        assertThat(scenario.approve(reservationId).get("status")).isEqualTo("APPROVED");

        assertThat(scheduler.armedCount()).isEqualTo(before);
    }
}
