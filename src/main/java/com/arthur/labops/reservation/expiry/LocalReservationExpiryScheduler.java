package com.arthur.labops.reservation.expiry;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "labops.reservation-expiry.mode", havingValue = "local", matchIfMissing = true)
public class LocalReservationExpiryScheduler implements ReservationExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(LocalReservationExpiryScheduler.class);

    private final TaskScheduler taskScheduler;
    private final ReservationDeadlineHandler deadlineHandler;

    /**
     * 已设置的截止任务，这样已有结论的预约可以撤掉自己的任务，而不是让它一直留在
     * 调度器队列里等到原定时间。以类型 + id 为键（不以时间点为键），所以重新调度是
     * 替换而不是累加。
     */
    private final Map<String, ScheduledFuture<?>> armed = new ConcurrentHashMap<>();

    public LocalReservationExpiryScheduler(TaskScheduler taskScheduler,
                                           ReservationDeadlineHandler deadlineHandler) {
        this.taskScheduler = taskScheduler;
        this.deadlineHandler = deadlineHandler;
    }

    @Override
    public void schedule(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(deadline, "deadline must not be null");
        String key = key(kind, reservationId);
        AtomicReference<ScheduledFuture<?>> self = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean(false);
        ScheduledFuture<?> future = taskScheduler.schedule(() -> {
            ScheduledFuture<?> own = self.get();
            if (own != null) {
                armed.remove(key, own);
            }
            try {
                deadlineHandler.fire(kind, reservationId);
            } finally {
                finished.set(true);
                own = self.get();
                if (own != null) {
                    armed.remove(key, own);
                }
            }
        }, deadline);
        self.set(future);
        ScheduledFuture<?> previous = armed.put(key, future);
        if (previous != null) {
            previous.cancel(false);
        }
        // 如果任务在 armed.put 完成之前就已执行完，立即回收。
        if (finished.get()) {
            armed.remove(key, future);
        }
    }

    @Override
    public void cancel(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        ScheduledFuture<?> future = armed.remove(key(kind, reservationId));
        if (future != null) {
            future.cancel(false);
            log.debug("Cancelled local reservation deadline kind={} reservationId={}", kind, reservationId);
        }
    }

    /** 供测试使用：调度器里还挂着多少个截止任务。 */
    public int armedCount() {
        return armed.size();
    }

    private static String key(ReservationDeadlineKind kind, Long reservationId) {
        return kind.name() + ':' + reservationId;
    }
}
