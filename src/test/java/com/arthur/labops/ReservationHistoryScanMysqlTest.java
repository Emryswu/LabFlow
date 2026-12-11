package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.reservation.expiry.ReservationExpiryCompensationJob;
import com.arthur.labops.user.PlatformUserRepository;

/**
 * Reservation history must not slow down the conflict check that runs inside the
 * equipment row lock. Before auto-completion every forgotten APPROVED row stayed
 * in the OCCUPIED statuses forever, and the only index the check could use ranged
 * over all of them: start_time has no lower bound in an overlap query. Checked
 * twice: while the history is still APPROVED (the end_time index bounds it) and
 * after the compensation scan has completed it (the status filter drops it).
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "labops.demo-data.enabled=false",
        "labops.reservation-expiry.scan-interval=3600000",
        "labops.payment.outbound.retry-interval=1h",
        "labops.reservation-completion.batch-size=5000",
        "spring.jpa.database-platform=org.hibernate.dialect.MySQLDialect"
})
@Import(ReservationHistoryScanMysqlTest.CaptureConfiguration.class)
@Timeout(180)
class ReservationHistoryScanMysqlTest {

    private static final int HISTORY = 2_000;

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withPassword("history_scan_test_password");

    @Autowired JdbcTemplate jdbc;
    @Autowired EquipmentRepository equipment;
    @Autowired PlatformUserRepository users;
    @Autowired ReservationRepository reservations;
    @Autowired ReservationExpiryCompensationJob compensationJob;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ConflictQueryCapture capture;

    @Test
    void lockedConflictCheckDoesNotGrowWithReservationHistory() {
        Long equipmentId = equipment.saveAndFlush(new Equipment(
                "HISTORY-SCAN", "历史扫描测试设备", "综合仪器", "H101")).getId();
        Long requesterId = users.findByUsername("student").orElseThrow().getId();
        Instant base = Instant.now().minus(400, ChronoUnit.DAYS);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < HISTORY; i++) {
            Instant start = base.plus(i, ChronoUnit.HOURS);
            rows.add(new Object[]{equipmentId, requesterId, Timestamp.from(start),
                    Timestamp.from(start.plus(30, ChronoUnit.MINUTES)), Timestamp.from(start), Timestamp.from(start)});
        }
        // Used and never marked complete by hand: the state every APPROVED row ended in before.
        jdbc.batchUpdate("""
                insert into equipment_reservations
                    (equipment_id, requester_id, requester_name, purpose,
                     start_time, end_time, status, created_at, expires_at, version)
                values (?, ?, '学生', '历史预约', ?, ?, 'APPROVED', ?, ?, 0)
                """, rows);
        jdbc.execute("analyze table equipment_reservations");

        Instant slotStart = Instant.now().plus(1, ChronoUnit.DAYS);
        Instant slotEnd = slotStart.plus(1, ChronoUnit.HOURS);
        runConflictCheck(equipmentId, slotStart, slotEnd);
        // Before the scan runs the history is still APPROVED. Without the
        // (status, end_time) index the only usable index ranged over every one of
        // those rows, inside the equipment row lock.
        assertThat(explainedRows(equipmentId, slotStart, slotEnd))
                .as("the locked conflict check must not read history that is still APPROVED")
                .isLessThan(100);

        // The completion scan itself must not read the history it drains row by row.
        runEndedScan();
        Map<String, Object> endedPlan = jdbc.queryForMap("explain " + capture.endedScan(),
                endedScanParameters(Instant.now()).toArray());
        assertThat(String.valueOf(endedPlan.get("possible_keys")))
                .as("ended-reservation scan usable indexes").contains("idx_reservation_status_end_time");

        compensationJob.expireOverduePendingReservations();

        assertThat(jdbc.queryForObject("""
                select count(*) from equipment_reservations
                where equipment_id = ? and status = 'COMPLETED'
                """, Long.class, equipmentId)).isEqualTo(HISTORY);
        jdbc.execute("analyze table equipment_reservations");
        assertThat(explainedRows(equipmentId, slotStart, slotEnd))
                .as("the locked conflict check must not grow with history")
                .isLessThan(100);
    }

    private void runConflictCheck(Long equipmentId, Instant start, Instant end) {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction ->
                reservations.findConflictsForUpdate(equipmentId, ReservationStatuses.OCCUPIED, end, start, null));
    }

    private void runEndedScan() {
        reservations.findEndedIdsInStatus(ReservationStatuses.CONFIRMED, Instant.now(), PageRequest.of(0, 1));
    }

    private long explainedRows(Long equipmentId, Instant start, Instant end) {
        String sql = capture.conflictCheck();
        assertThat(sql).as("conflict check SQL captured from the repository").isNotNull();
        // Bind order follows the JPQL: equipment, statuses, end, start, exclude (twice).
        List<Object> parameters = new ArrayList<>();
        parameters.add(equipmentId);
        ReservationStatuses.OCCUPIED.stream().map(Enum::name).forEach(parameters::add);
        parameters.add(Timestamp.from(end));
        parameters.add(Timestamp.from(start));
        parameters.add(null);
        parameters.add(null);
        assertThat(sql.chars().filter(c -> c == '?').count()).as("bind parameters of " + sql)
                .isEqualTo(parameters.size());
        Map<String, Object> plan = jdbc.queryForMap("explain " + sql, parameters.toArray());
        return ((Number) plan.get("rows")).longValue();
    }

    private static List<Object> endedScanParameters(Instant now) {
        List<Object> parameters = new ArrayList<>();
        ReservationStatuses.CONFIRMED.stream().map(Enum::name).forEach(parameters::add);
        parameters.add(Timestamp.from(now));
        parameters.add(1);
        return parameters;
    }

    /** Keeps the last conflict check and ended-reservation scan Hibernate sent. */
    static class ConflictQueryCapture implements StatementInspector {
        private final List<String> conflictChecks = new CopyOnWriteArrayList<>();
        private final List<String> endedScans = new CopyOnWriteArrayList<>();

        @Override
        public String inspect(String statement) {
            String normalized = statement.toLowerCase(Locale.ROOT);
            if (normalized.contains("from equipment_reservations") && normalized.contains(" for update")
                    && normalized.contains("end_time>")) {
                conflictChecks.add(statement);
            }
            if (normalized.startsWith("select") && normalized.contains("from equipment_reservations")
                    && normalized.contains("end_time<=") && normalized.contains(" limit ")) {
                endedScans.add(statement);
            }
            return statement;
        }

        String conflictCheck() {
            return conflictChecks.isEmpty() ? null : conflictChecks.getLast();
        }

        String endedScan() {
            return endedScans.isEmpty() ? null : endedScans.getLast();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CaptureConfiguration {
        @Bean
        ConflictQueryCapture conflictQueryCapture() {
            return new ConflictQueryCapture();
        }

        @Bean
        HibernatePropertiesCustomizer captureConflictSql(ConflictQueryCapture capture) {
            return properties -> properties.put("hibernate.session_factory.statement_inspector", capture);
        }
    }
}
