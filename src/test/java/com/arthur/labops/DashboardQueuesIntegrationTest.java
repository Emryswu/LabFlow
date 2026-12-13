package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderPriority;
import com.arthur.labops.workorder.WorkOrderStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:dashboard-queues;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "labops.demo-data.enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class DashboardQueuesIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservations;
    @Autowired FaultWorkOrderRepository workOrders;
    @Autowired PlatformUserRepository users;

    @Test
    void upcomingScheduleFiltersBeforeLimitingAndIsOnlyReturnedToTeachers() throws Exception {
        Equipment equipment = equipment("QUEUES-R");
        Instant near = Instant.now().plusSeconds(600);
        Long student = userId("student");
        Reservation older = booking(equipment, student, "older-upcoming", near);
        older.approve();
        reservations.save(older);
        for (int i = 0; i < 12; i++) {
            Reservation rejected = booking(equipment, student, "recent-rejected-" + i, near.plusSeconds(i));
            rejected.reject();
            reservations.save(rejected);
        }
        Reservation ended = booking(equipment, student, "ended-approved", near.minusSeconds(7200));
        ended.approve();
        reservations.saveAndFlush(ended);

        String teacher = signIn("teacher", "teacher123");
        request("/api/reservations?size=12&sort=id,desc", teacher)
                .andExpect(jsonPath("$.content[*].purpose", not(hasItem("older-upcoming"))));
        request("/api/dashboard/queues", teacher)
                .andExpect(jsonPath("$.upcomingSchedule[0].purpose").value("older-upcoming"))
                .andExpect(jsonPath("$.upcomingSchedule.length()").value(1))
                .andExpect(jsonPath("$.openOrders").isEmpty());
        request("/api/dashboard/queues", signIn("student", "student123"))
                .andExpect(jsonPath("$.upcomingSchedule").isEmpty())
                .andExpect(jsonPath("$.claimPool").isEmpty())
                .andExpect(jsonPath("$.myInProgress").isEmpty())
                .andExpect(jsonPath("$.openOrders").isEmpty());
    }

    @Test
    void technicianPreviewsFindOlderClaimableAndAssignedRowsButNotRetiredOrOtherTechnicians() throws Exception {
        Equipment equipment = equipment("QUEUES-T");
        Long technician = userId("technician");
        Long otherTechnician = userId("technician2");
        workOrders.save(fault(equipment, "older-claimable"));
        FaultWorkOrder mine = fault(equipment, "older-mine");
        mine.assign(technician);
        mine.transitionTo(WorkOrderStatus.RESOLVED);
        workOrders.save(mine);
        for (int i = 0; i < 12; i++) {
            FaultWorkOrder closed = fault(equipment, "recent-closed-" + i);
            closed.assign(technician);
            closed.transitionTo(WorkOrderStatus.CLOSED);
            workOrders.save(closed);
        }
        FaultWorkOrder someoneElses = fault(equipment, "other-technician");
        someoneElses.assign(otherTechnician);
        workOrders.save(someoneElses);
        Equipment retired = equipment("QUEUES-RET");
        retired.retire();
        equipmentRepository.save(retired);
        workOrders.saveAndFlush(fault(retired, "retired-fault"));

        String token = signIn("technician", "tech123");
        request("/api/work-orders?size=12&sort=id,desc", token)
                .andExpect(jsonPath("$.content[*].title", not(hasItem("older-claimable"))))
                .andExpect(jsonPath("$.content[*].title", not(hasItem("older-mine"))));
        request("/api/dashboard/queues", token)
                .andExpect(jsonPath("$.claimPool[0].title").value("older-claimable"))
                .andExpect(jsonPath("$.claimPool.length()").value(1))
                .andExpect(jsonPath("$.myInProgress[0].title").value("older-mine"))
                .andExpect(jsonPath("$.myInProgress.length()").value(1))
                .andExpect(jsonPath("$.openOrders").isEmpty());
    }

    @Test
    void adminOpenOrdersIncludesOlderActiveDiscrepanciesButNotNewerClosedOrders() throws Exception {
        Equipment equipment = equipment("QUEUES-A");
        workOrders.save(FaultWorkOrder.discrepancy(equipment, userId("admin"), "queues-discrepancy",
                "older-open-discrepancy", "对账差异", WorkOrderPriority.HIGH));
        for (int i = 0; i < 12; i++) {
            FaultWorkOrder closed = fault(equipment, "recent-closed-" + i);
            closed.transitionTo(WorkOrderStatus.CLOSED);
            workOrders.save(closed);
        }
        workOrders.flush();

        String token = signIn("admin", "admin123");
        request("/api/work-orders?size=12&sort=id,desc", token)
                .andExpect(jsonPath("$.content[*].title", not(hasItem("older-open-discrepancy"))));
        request("/api/dashboard/queues", token)
                .andExpect(jsonPath("$.openOrders[0].title").value("older-open-discrepancy"))
                .andExpect(jsonPath("$.openOrders.length()").value(1))
                .andExpect(jsonPath("$.claimPool").isEmpty())
                .andExpect(jsonPath("$.myInProgress").isEmpty());
    }

    private Equipment equipment(String code) {
        return equipmentRepository.save(new Equipment(code, "看板测试设备", "综合仪器", "测试楼 A01"));
    }

    private Reservation booking(Equipment equipment, Long student, String purpose, Instant start) {
        return new Reservation(equipment, student, "学生", purpose, start, start.plusSeconds(3600), start);
    }

    private FaultWorkOrder fault(Equipment equipment, String title) {
        return new FaultWorkOrder(equipment, userId("student"), "学生", title, "故障说明", WorkOrderPriority.MEDIUM);
    }

    private Long userId(String username) {
        return users.findByUsername(username).orElseThrow().getId();
    }

    private String signIn(String username, String password) throws Exception {
        return bearer(mvc, mapper, username, password);
    }

    private ResultActions request(String url, String token) throws Exception {
        return mvc.perform(get(url).header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isOk());
    }
}
