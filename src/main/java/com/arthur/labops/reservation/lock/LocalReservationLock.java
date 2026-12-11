package com.arthur.labops.reservation.lock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "labops.reservation-lock.mode", havingValue = "local", matchIfMissing = true)
public class LocalReservationLock implements ReservationLock {

    private static final String EQUIPMENT_PREFIX = "equipment:";
    private static final String USER_PREFIX = "user:";

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public <T> T withEquipmentLock(Long equipmentId, Supplier<T> action) {
        return withLocks(List.of(ReservationLockKeys.equipmentKey(EQUIPMENT_PREFIX, equipmentId)), action);
    }

    @Override
    public <T> T withSlotLocks(Long equipmentId, Instant startTime, Instant endTime, Supplier<T> action) {
        return withLocks(ReservationLockKeys.forWindow(EQUIPMENT_PREFIX, equipmentId, startTime, endTime), action);
    }

    @Override
    public <T> T withUserLock(Long userId, Supplier<T> action) {
        return withLocks(List.of(ReservationLockKeys.userKey(USER_PREFIX, userId)), action);
    }

    private <T> T withLocks(List<String> keys, Supplier<T> action) {
        Objects.requireNonNull(action, "action must not be null");
        List<ReentrantLock> acquired = new ArrayList<>(keys.size());
        try {
            for (String key : keys) {
                ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock(true));
                lock.lock();
                acquired.add(lock);
            }
            return action.get();
        } finally {
            for (int i = acquired.size() - 1; i >= 0; i--) {
                acquired.get(i).unlock();
            }
        }
    }
}
