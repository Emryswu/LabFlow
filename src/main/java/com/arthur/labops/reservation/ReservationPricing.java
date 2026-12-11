package com.arthur.labops.reservation;

import java.time.Duration;
import java.time.Instant;

/** 在收费设备上预约要花多少钱。为零表示设备免费。 */
final class ReservationPricing {

    private ReservationPricing() {
    }

    /**
     * 价格按小时计，按<em>开始了的</em>分钟收费，并向上取整到分，这样平台永远不会因为
     * 舍入误差少收钱。
     *
     * <p>每一次舍入都是向上，而且每一次都很要紧。{@code Duration.toMinutes()} 和
     * {@code toSeconds()} 都会截断，所以无论在哪个边界截断，足够短的预约都会算成零元，
     * 然后落进 {@code amount <= 0} 分支，被悄悄当成免费设备。预约没有最短时长限制，
     * 所以这两种情况都能从公开 API 触发。
     */
    static long amountCents(long hourlyPriceCents, Instant startTime, Instant endTime) {
        if (hourlyPriceCents <= 0) {
            return 0L;
        }
        Duration duration = Duration.between(startTime, endTime);
        // 先对不足一秒的部分向上取整。toSeconds() 和原来的 toMinutes() 一样会截断，
        // 只在分钟边界取整的话，500 毫秒的预约仍会算成零元，又落回免费路径。
        long startedSeconds = duration.getNano() > 0 ? duration.getSeconds() + 1 : duration.getSeconds();
        long startedMinutes = Math.ceilDiv(startedSeconds, 60L);
        // 有最长时长规则和 Equipment 上的价格上限兜着，实际不会溢出；万一溢出，
        // 用精确运算报错而不是悄悄回绕。
        return Math.ceilDiv(Math.multiplyExact(hourlyPriceCents, startedMinutes), 60L);
    }
}
