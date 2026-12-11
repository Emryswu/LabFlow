package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.user.PlatformUserRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code reservationsToday} 以前统计今天开始的所有预约，不分状态，用的还是闭区间：
 * 已取消和已驳回的申请会出现在今天的日程里，恰好在下一个午夜开始的也会。
 * 数据随测试事务回滚；断言比较增量，因为其他测试类共用同一个数据库。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class DashboardTodayScheduleIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EquipmentRepository equipmentRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private PlatformUserRepository userRepository;

    @Test
    void todaysScheduleCountsOnlyReservationsStillOnTheCalendar() throws Exception {
        String teacher = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        long before = reservationsToday(teacher);

        Equipment equipment = equipmentRepository.saveAndFlush(
                new Equipment("TODAY-" + System.nanoTime(), "今日排期测试设备", "综合仪器", "实验楼 T102"));
        Long studentId = userId("student");
        // 今天已取消：不在日程上。
        Reservation cancelled = reservation(equipment, studentId, "林知夏", daysAgo(0));
        cancelled.cancel();
        reservationRepository.saveAndFlush(cancelled);
        // 恰好在下一个午夜开始：属于明天的日程，不是今天的。
        Instant tomorrow = LocalDate.now(ZoneId.systemDefault()).plusDays(1)
                .atStartOfDay(ZoneId.systemDefault()).toInstant();
        reservationRepository.saveAndFlush(new Reservation(equipment, studentId, "林知夏", "跨午夜",
                tomorrow, tomorrow.plus(1, ChronoUnit.HOURS), tomorrow));
        // 今天在等审批：在日程上。
        reservation(equipment, studentId, "林知夏", daysAgo(0));

        assertThat(reservationsToday(teacher) - before).isEqualTo(1);
    }

    private long reservationsToday(String token) throws Exception {
        byte[] body = mockMvc.perform(get("/api/dashboard/stats").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        Map<String, Object> stats = objectMapper.readValue(body, new TypeReference<>() {});
        return ((Number) stats.get("reservationsToday")).longValue();
    }

    private Long userId(String username) {
        return userRepository.findByUsername(username).orElseThrow().getId();
    }

    /** {@code days} 天前的本地中午：离两个午夜都很远。 */
    private static Instant daysAgo(int days) {
        ZoneId zone = ZoneId.systemDefault();
        return LocalDate.now(zone).minusDays(days).atTime(LocalTime.NOON).atZone(zone).toInstant();
    }

    private Reservation reservation(Equipment equipment, Long requesterId, String requesterName, Instant start) {
        return reservationRepository.saveAndFlush(new Reservation(
                equipment, requesterId, requesterName, "今日排期", start, start.plus(1, ChronoUnit.HOURS), start));
    }
}
