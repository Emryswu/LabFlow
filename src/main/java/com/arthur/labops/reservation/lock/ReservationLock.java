package com.arthur.labops.reservation.lock;

import java.time.Instant;
import java.util.function.Supplier;

public interface ReservationLock {

    <T> T withEquipmentLock(Long equipmentId, Supplier<T> action);

    /**
     * 为 {@code [startTime, endTime)} 按 UTC epoch-day 升序获取按日期分片的设备锁，
     * 这样不同日期的预约不会在一把粗粒度的整台设备锁后面排队。
     */
    <T> T withSlotLocks(Long equipmentId, Instant startTime, Instant endTime, Supplier<T> action);

    /**
     * 每个用户一把锁，让配额检查在不同设备 id 之间也不会竞争。始终先拿用户锁再拿
     * 设备锁，保持单一的加锁顺序。
     */
    <T> T withUserLock(Long userId, Supplier<T> action);
}
