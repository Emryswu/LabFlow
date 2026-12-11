package com.arthur.labops.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class DailyBucketsTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalDate FIRST_DAY = LocalDate.of(2026, 10, 4);

    @Test
    void cutsDaysAtLocalMidnightNotUtcMidnight() {
        // 15:59:59Z 是上海时间 10 月 10 日 23:59:59；再过一秒就是 10 月 11 日。
        List<Long> counts = DailyBuckets.count(List.of(
                Instant.parse("2026-10-10T15:59:59Z"),
                Instant.parse("2026-10-10T16:00:00Z")), FIRST_DAY, 14, SHANGHAI);

        assertThat(counts.get(6)).isEqualTo(1);
        assertThat(counts.get(7)).isEqualTo(1);
    }

    @Test
    void ignoresTimestampsOutsideTheWindowAndNulls() {
        List<Long> counts = DailyBuckets.count(Arrays.asList(
                Instant.parse("2026-10-03T15:59:59Z"), // 本地 10 月 3 日：窗口前一天
                Instant.parse("2026-10-03T16:00:00Z"), // 本地 10 月 4 日：第一天
                Instant.parse("2026-10-17T15:59:59Z"), // 本地 10 月 17 日：最后一天
                Instant.parse("2026-10-17T16:00:00Z"), // 本地 10 月 18 日：窗口之后
                null), FIRST_DAY, 14, SHANGHAI);

        assertThat(counts).hasSize(14);
        assertThat(counts.get(0)).isEqualTo(1);
        assertThat(counts.get(13)).isEqualTo(1);
        assertThat(counts.stream().mapToLong(Long::longValue).sum()).isEqualTo(2);
    }

    @Test
    void daysListsEveryDateOldestFirst() {
        assertThat(DailyBuckets.days(FIRST_DAY, 14))
                .hasSize(14)
                .startsWith(FIRST_DAY)
                .endsWith(LocalDate.of(2026, 10, 17));
    }
}
