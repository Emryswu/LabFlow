package com.arthur.labops.reservation.expiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 本地调度器的登记逻辑。在有 {@code cancel} 之前，每个已审批或已取消的预约都会让任务
 * 一直留在调度器队列里等到原定时间：触发时无害，但期间会无限增长，加上付款窗口后
 * 增长速度还会翻倍。
 */
class LocalReservationExpirySchedulerTest {

    private ThreadPoolTaskScheduler taskScheduler;
    private RecordingDeadlineHandler deadlineHandler;
    private LocalReservationExpiryScheduler scheduler;

    @BeforeEach
    void setUp() {
        taskScheduler = new ThreadPoolTaskScheduler();
        taskScheduler.setPoolSize(2);
        taskScheduler.initialize();
        deadlineHandler = new RecordingDeadlineHandler();
        scheduler = new LocalReservationExpiryScheduler(taskScheduler, deadlineHandler);
    }

    @AfterEach
    void tearDown() {
        taskScheduler.shutdown();
    }

    @Test
    void cancelledDeadlineIsDroppedAndNeverFires() throws Exception {
        Instant deadline = Instant.now().plusMillis(300);
        scheduler.schedule(ReservationDeadlineKind.APPROVAL, 1L, deadline);
        assertThat(scheduler.armedCount()).isEqualTo(1);

        scheduler.cancel(ReservationDeadlineKind.APPROVAL, 1L, deadline);
        assertThat(scheduler.armedCount())
                .as("a settled reservation must not keep a task parked in the scheduler")
                .isZero();

        TimeUnit.MILLISECONDS.sleep(600);
        assertThat(deadlineHandler.fired).isEmpty();
    }

    /**
     * 一个预约可能先有审批截止，之后再有付款截止。取消其中一个必须保留另一个，否则批准
     * 预约会悄悄撤销它刚打开的付款窗口。
     */
    @Test
    void approvalAndPaymentDeadlinesAreTrackedIndependently() {
        Instant approvalDeadline = Instant.now().plus(Duration.ofMinutes(5));
        Instant paymentDeadline = Instant.now().plus(Duration.ofMinutes(10));

        scheduler.schedule(ReservationDeadlineKind.APPROVAL, 7L, approvalDeadline);
        scheduler.schedule(ReservationDeadlineKind.PAYMENT, 7L, paymentDeadline);
        assertThat(scheduler.armedCount()).isEqualTo(2);

        scheduler.cancel(ReservationDeadlineKind.APPROVAL, 7L, approvalDeadline);
        assertThat(scheduler.armedCount()).isEqualTo(1);

        scheduler.cancel(ReservationDeadlineKind.PAYMENT, 7L, paymentDeadline);
        assertThat(scheduler.armedCount()).isZero();
    }

    @Test
    void reschedulingReplacesRatherThanAccumulates() {
        scheduler.schedule(ReservationDeadlineKind.PAYMENT, 3L, Instant.now().plus(Duration.ofMinutes(5)));
        scheduler.schedule(ReservationDeadlineKind.PAYMENT, 3L, Instant.now().plus(Duration.ofMinutes(9)));

        assertThat(scheduler.armedCount()).isEqualTo(1);
    }

    @Test
    void firedDeadlineReleasesItsSlot() throws Exception {
        scheduler.schedule(ReservationDeadlineKind.PAYMENT, 5L, Instant.now().plusMillis(100));

        TimeUnit.MILLISECONDS.sleep(600);
        assertThat(deadlineHandler.fired)
                .containsExactly(Map.entry(ReservationDeadlineKind.PAYMENT, 5L));
        assertThat(scheduler.armedCount())
                .as("a deadline that already fired must not stay in the map either")
                .isZero();
    }

    @Test
    void pastDeadlineFiresImmediatelyWithoutLeakingArmedSlot() throws Exception {
        CountDownLatch fired = new CountDownLatch(1);
        LocalReservationExpiryScheduler directScheduler = new LocalReservationExpiryScheduler(
                taskScheduler,
                new ReservationDeadlineHandler(null, null) {
                    @Override
                    public boolean fire(ReservationDeadlineKind kind, Long reservationId) {
                        fired.countDown();
                        return true;
                    }
                });

        directScheduler.schedule(ReservationDeadlineKind.APPROVAL, 42L, Instant.now().minusSeconds(5));
        assertThat(fired.await(2, TimeUnit.SECONDS)).isTrue();
        TimeUnit.MILLISECONDS.sleep(50);
        assertThat(directScheduler.armedCount()).isZero();
    }

    @Test
    void reschedulingWhilePreviousTaskIsRunningDoesNotEvictNewSlot() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch allowFirstFinish = new CountDownLatch(1);
        LocalReservationExpiryScheduler racingScheduler = new LocalReservationExpiryScheduler(
                taskScheduler,
                new ReservationDeadlineHandler(null, null) {
                    @Override
                    public boolean fire(ReservationDeadlineKind kind, Long reservationId) {
                        firstEntered.countDown();
                        try {
                            allowFirstFinish.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return true;
                    }
                });

        racingScheduler.schedule(ReservationDeadlineKind.APPROVAL, 99L, Instant.now().minusSeconds(1));
        assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue();

        Instant nextDeadline = Instant.now().plus(Duration.ofMinutes(10));
        racingScheduler.schedule(ReservationDeadlineKind.APPROVAL, 99L, nextDeadline);
        assertThat(racingScheduler.armedCount()).isEqualTo(1);

        allowFirstFinish.countDown();
        TimeUnit.MILLISECONDS.sleep(100);

        assertThat(racingScheduler.armedCount())
                .as("old task cleanup must not remove the newly scheduled entry")
                .isEqualTo(1);
        racingScheduler.cancel(ReservationDeadlineKind.APPROVAL, 99L, nextDeadline);
        assertThat(racingScheduler.armedCount()).isZero();
    }

    @Test
    void scheduleAndCancelRejectNullArguments() {
        Instant deadline = Instant.now().plusSeconds(60);
        assertThatThrownBy(() -> scheduler.schedule(null, 1L, deadline))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> scheduler.schedule(ReservationDeadlineKind.APPROVAL, null, deadline))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> scheduler.schedule(ReservationDeadlineKind.APPROVAL, 1L, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> scheduler.cancel(null, 1L, deadline))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> scheduler.cancel(ReservationDeadlineKind.APPROVAL, null, deadline))
                .isInstanceOf(NullPointerException.class);
    }

    private static final class RecordingDeadlineHandler extends ReservationDeadlineHandler {
        private final List<Map.Entry<ReservationDeadlineKind, Long>> fired = new CopyOnWriteArrayList<>();

        private RecordingDeadlineHandler() {
            super(null, null);
        }

        @Override
        public boolean fire(ReservationDeadlineKind kind, Long reservationId) {
            fired.add(Map.entry(kind, reservationId));
            return true;
        }
    }
}
