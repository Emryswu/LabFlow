package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentIdempotency;
import com.arthur.labops.payment.PaymentRequest;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentRequestRetryJob;
import com.arthur.labops.payment.PaymentRequestStatus;
import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.PaymentTransactionType;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 工单写入丢失的 ABANDONED 请求，最终也必须恰好有一张工单：状态先于工单自己的事务
 * 提交，而之后再也没有别的东西会回头看 ABANDONED 请求。
 */
@SpringBootTest(properties = {
        "labops.payment.window=10m",
        "labops.payment.channel.callback-mode=MANUAL",
        "labops.payment.outbound.retry-interval=1h",
        "spring.datasource.url=jdbc:h2:mem:abandoned-ticket-backstop;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "labops.payment.channel.bill-directory=target/test-channel-bills/abandoned-ticket-backstop"
})
@AutoConfigureMockMvc
class AbandonedPaymentTicketBackstopIntegrationTest {

    private static final long PRICE_CENTS = 6_000L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SimulatedPaymentChannel channel;
    @Autowired private PaymentRequestRepository requests;
    @Autowired private FaultWorkOrderRepository tickets;
    @Autowired private PaymentRequestRetryJob retryJob;

    private String orderNo;

    @BeforeEach
    void setUp() throws Exception {
        TestAuth.clearCache();
        channel.reset();
        PaymentScenario scenario = new PaymentScenario(mockMvc, objectMapper);
        Long equipmentId = scenario.createPricedEquipment("ABANDON-BACKSTOP", PRICE_CENTS);
        Long reservationId = scenario.createReservation(equipmentId, 1);
        scenario.approve(reservationId);
        orderNo = PaymentService.orderNoFor(reservationId);
    }

    @Test
    void backstopRaisesTheLostTicketOnceAndOnlyOnce() {
        // 发送路径在 markFailed 提交了 ABANDONED、随后的工单事务又抛异常时留下的状态。
        String refundKey = PaymentIdempotency.cancellationRefund(orderNo);
        PaymentRequest request = abandoned(orderNo, refundKey);
        String ticketKey = "outbound|" + refundKey;
        assertThat(tickets.existsByDiscrepancyKey(ticketKey)).isFalse();
        assertThat(requests.findAbandonedWithoutTicket())
                .extracting(PaymentRequest::getIdempotencyKey).contains(refundKey);

        retryJob.raiseMissingAbandonedTickets();

        assertOneTicket(ticketKey, request);
        assertThat(requests.findAbandonedWithoutTicket())
                .extracting(PaymentRequest::getIdempotencyKey).doesNotContain(refundKey);

        retryJob.raiseMissingAbandonedTickets();
        retryJob.retryDueRequests();

        assertOneTicket(ticketKey, request);
        assertThat(requests.findByIdempotencyKey(refundKey).orElseThrow().getStatus())
                .isEqualTo(PaymentRequestStatus.ABANDONED);
    }

    @Test
    void requestsWithoutAResolvableOrderAreNotRescannedForever() {
        // 工单服务对这些只能记审计日志；把它们选出来，每次扫描都会写同一行审计。
        String unknownOrder = "LF-UNKNOWN-" + System.nanoTime();
        abandoned(unknownOrder, PaymentIdempotency.cancellationRefund(unknownOrder));

        assertThat(requests.findAbandonedWithoutTicket())
                .extracting(PaymentRequest::getOrderNo).doesNotContain(unknownOrder);
    }

    private PaymentRequest abandoned(String order, String key) {
        PaymentRequest request = new PaymentRequest(order, key, PaymentTransactionType.REFUND, PRICE_CENTS);
        boolean exhausted = false;
        while (!exhausted) {
            exhausted = request.markFailed("java.lang.IllegalStateException: transport failure");
        }
        return requests.saveAndFlush(request);
    }

    private void assertOneTicket(String ticketKey, PaymentRequest request) {
        assertThat(tickets.findAll())
                .filteredOn(ticket -> ticketKey.equals(ticket.getDiscrepancyKey()))
                .singleElement().satisfies(ticket -> assertThat(ticket.getDescription())
                        .contains("REFUND", String.valueOf(request.getAttempts()), request.getLastError()));
    }
}