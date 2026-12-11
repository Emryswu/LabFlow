package com.arthur.labops.dashboard;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * 把原始时间戳折算成每个自然日一个计数。
 *
 * <p>日期分界是服务器本地的午夜，不是 UTC 午夜。在 Java 里算而不用
 * {@code GROUP BY DATE(created_at)}，是为了让 H2 和 MySQL 结果一致：两者都会按
 * 会话时区切日，而存储的时间点用的是 UTC，国内晚上的预约会全被挪到第二天。
 */
final class DailyBuckets {

    private DailyBuckets() {
    }

    /** 从 {@code firstDay} 起算 {@code days} 天；范围外的时间戳忽略。 */
    static List<Long> count(Collection<Instant> timestamps, LocalDate firstDay, int days, ZoneId zone) {
        long[] counts = new long[days];
        for (Instant timestamp : timestamps) {
            if (timestamp == null) {
                continue;
            }
            long index = ChronoUnit.DAYS.between(firstDay, timestamp.atZone(zone).toLocalDate());
            if (index >= 0 && index < days) {
                counts[(int) index]++;
            }
        }
        return Arrays.stream(counts).boxed().toList();
    }

    static List<LocalDate> days(LocalDate firstDay, int days) {
        return firstDay.datesUntil(firstDay.plusDays(days)).toList();
    }
}
