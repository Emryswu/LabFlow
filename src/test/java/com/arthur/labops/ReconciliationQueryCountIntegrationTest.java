package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arthur.labops.payment.PaymentService;
import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.payment.reconcile.ReconciliationReport;
import com.arthur.labops.payment.reconcile.ReconciliationService;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Reconciliation reads each balanced order's status. It used to do that with one
 * query per order, so a busy day cost as many round trips as it had orders. The
 * number of statements must stay flat as the day gets busier.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reconcile-query-count;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "labops.demo-data.enabled=false",
        "labops.reservation-max-active-per-user=100",
        "labops.payment.channel.callback-mode=IMMEDIATE",
        "labops.payment.channel.bill-directory=target/test-channel-bills/query-count",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.arthur.labops.SqlCaptureStatementInspector"
})
@AutoConfigureMockMvc
class ReconciliationQueryCountIntegrationTest {

    private static final long HOURLY_PRICE_CENTS = 5_000L;
    private static final long PAID_CENTS = 5_000L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatedPaymentChannel channel;

    @Autowired
    private ReconciliationService reconciliationService;

    private PaymentScenario scenario;

    @BeforeEach
    void setUp() {
        TestAuth.clearCache();
        channel.reset();
        scenario = new PaymentScenario(mockMvc, objectMapper);
    }

    @Test
    void statementCountDoesNotGrowWithTheNumberOfOrders() throws Exception {
        LocalDate settlementDate = LocalDate.now(ZoneOffset.UTC);

        payOrders(3);
        List<String> fewOrders = reconcileCapturingSql(settlementDate, 3);

        payOrders(27);
        List<String> manyOrders = reconcileCapturingSql(settlementDate, 30);

        assertThat(manyOrders)
                .as("ten times the orders must not mean more statements")
                .hasSameSizeAs(fewOrders);
        assertThat(manyOrders)
                .as("every order's row comes back in one batched read")
                .filteredOn(sql -> sql.contains(" from payment_orders "))
                .hasSize(1);
    }

    private void payOrders(int count) throws Exception {
        for (int i = 0; i < count; i++) {
            Long equipmentId = scenario.createPricedEquipment("PAY-QC", HOURLY_PRICE_CENTS);
            Long reservationId = scenario.createReservation(equipmentId, 1);
            scenario.approve(reservationId);
            channel.charge(PaymentService.orderNoFor(reservationId), PAID_CENTS);
        }
    }

    private List<String> reconcileCapturingSql(LocalDate settlementDate, int expectedOrders) {
        channel.writeDailyBill(settlementDate);
        SqlCaptureStatementInspector.clear();
        ReconciliationReport report = reconciliationService.reconcile(settlementDate);
        List<String> statements = SqlCaptureStatementInspector.snapshot();

        assertThat(report.comparedOrders()).isEqualTo(expectedOrders);
        assertThat(report.discrepancies())
                .as("every order is paid and balanced, so this run measures the clean path")
                .isEmpty();
        return statements;
    }
}
