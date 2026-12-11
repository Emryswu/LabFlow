package com.arthur.labops.reservation.expiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;

/**
 * 针对真实 RabbitMQ broker 的端到端证明（通常就是生产验证已经在用的 docker-compose
 * {@code labflow-rabbitmq}）。
 *
 * <p>先调度一个长延迟，再调度一个短延迟；短的那个预约必须经由 Rabbit 路径过期，而长的
 * 那个仍是 PENDING。在旧的共享 FIFO + 按消息 TTL 设计下，短消息会被挡住。
 *
 * <p>{@code 127.0.0.1:5672} 连不上时自动跳过，这样纯离线的 {@code mvn test} 保持绿色。
 */
@SpringBootTest(properties = {
        "labops.reservation-expiry.mode=rabbit",
        "labops.reservation-lock.mode=local",
        // 测试期间补偿不能抢走短过期的这场竞争。
        "labops.reservation-expiry.scan-interval=3600000",
        "labops.reservation-approval-timeout=1h",
        "spring.rabbitmq.listener.simple.auto-startup=true",
        "spring.rabbitmq.listener.direct.auto-startup=true",
        // 独立的拓扑，这样正在运行的生产后端不会抢走测试消息。
        "labops.reservation-expiry.rabbit.expiry-exchange=labops.reservation.expiry.exchange.test",
        "labops.reservation-expiry.rabbit.expiry-queue=labops.reservation.expiry.queue.test",
        "labops.reservation-expiry.rabbit.expiry-routing-key=reservation.expire.test",
        "labops.reservation-expiry.rabbit.delay-queue-prefix=labops.reservation.expiry.delay.test.",
        "management.health.redis.enabled=false",
        "management.health.rabbit.enabled=false"
})
class RabbitReservationExpiryOrderingIntegrationTest {

    @BeforeAll
    static void requireLocalRabbit() {
        assumeTrue(isPortOpen("127.0.0.1", 5672),
                "Skip HOL Rabbit IT: no broker on 127.0.0.1:5672 (start docker-compose middleware to enable)");
    }

    @DynamicPropertySource
    static void rabbitProps(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", () -> "127.0.0.1");
        registry.add("spring.rabbitmq.port", () -> 5672);
        registry.add("spring.rabbitmq.username",
                () -> firstNonBlank(System.getenv("RABBITMQ_USERNAME"), "labops"));
        registry.add("spring.rabbitmq.password",
                () -> firstNonBlank(System.getenv("RABBITMQ_PASSWORD"), "labflow_rabbit_verify_only"));
    }

    @Autowired
    private RabbitReservationExpiryScheduler scheduler;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private EquipmentRepository equipmentRepository;

    @Autowired
    private PlatformUserRepository userRepository;

    @Test
    @Timeout(value = 45, unit = TimeUnit.SECONDS)
    void shortDelayIsProcessedBeforeLongDelayEvenWhenLongWasScheduledFirst() throws Exception {
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();

        Instant now = Instant.now();
        // 数据库 expiresAt 比 broker 触发时间略早，这样 expireIfPending 能容忍 broker TTL 的抖动。
        Instant longExpiresAt = now.plusSeconds(20);
        Instant shortExpiresAt = now.plusSeconds(1);
        Instant longScheduleAt = now.plusSeconds(25);
        Instant shortScheduleAt = now.plusSeconds(2);

        // 数据库 expiresAt 必须和调度的触发时间一致（expireIfPending 检查 expiresAt <= now）。
        Reservation longPending = createPending(student, "LONG", longExpiresAt);
        Reservation shortPending = createPending(student, "SHORT", shortExpiresAt);

        // 先放长的：在旧的共享 FIFO 设计下，它会挡住短消息。
        scheduler.schedule(longPending.getId(), longScheduleAt);
        scheduler.schedule(shortPending.getId(), shortScheduleAt);

        long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (System.nanoTime() < deadline) {
            Reservation shortRow = reservationRepository.findById(shortPending.getId()).orElseThrow();
            Reservation longRow = reservationRepository.findById(longPending.getId()).orElseThrow();
            if (shortRow.getStatus() == ReservationStatus.EXPIRED
                    && longRow.getStatus() == ReservationStatus.PENDING) {
                break;
            }
            Thread.sleep(150);
        }

        Reservation shortAfter = reservationRepository.findById(shortPending.getId()).orElseThrow();
        Reservation longAfter = reservationRepository.findById(longPending.getId()).orElseThrow();

        assertThat(shortAfter.getStatus())
                .as("short-delay reservation must expire first via Rabbit DLX path")
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(longAfter.getStatus())
                .as("long-delay reservation must still be PENDING (proves no HOL wait on 25s message)")
                .isEqualTo(ReservationStatus.PENDING);
    }

    private Reservation createPending(PlatformUser student, String codeSuffix, Instant expiresAt) {
        Equipment equipment = equipmentRepository.save(new Equipment(
                "HOL-" + codeSuffix + "-" + System.nanoTime(),
                "HOL test " + codeSuffix,
                "test",
                "lab"));

        Instant start = Instant.now().plus(Duration.ofDays(3));
        Instant end = start.plus(Duration.ofHours(1));
        Reservation reservation = new Reservation(
                equipment,
                student.getId(),
                student.getDisplayName(),
                "HOL ordering " + codeSuffix,
                start,
                end,
                expiresAt);
        return reservationRepository.save(reservation);
    }

    private static boolean isPortOpen(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 400);
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
