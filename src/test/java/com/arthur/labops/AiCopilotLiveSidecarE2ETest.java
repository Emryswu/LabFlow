package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentRequest;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentTransactionType;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderPriority;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 真刀真枪跨进程 E2E 联调测试：Java Spring Boot -> HTTP (NO_PROXY) -> 真实运行中的 Python FastAPI Sidecar。
 *
 * <p>仅当显式传入 {@code -Dlabops.live-sidecar-e2e=true} 时执行，默认 CI 环境下自动跳过。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@EnabledIfSystemProperty(named = "labops.live-sidecar-e2e", matches = "true")
class AiCopilotLiveSidecarE2ETest {

    @DynamicPropertySource
    static void configureLiveSidecar(DynamicPropertyRegistry registry) {
        registry.add("labops.ai-copilot.enabled", () -> "true");
        registry.add("labops.ai-copilot.shared-secret",
                () -> System.getenv("LABFLOW_SIDECAR_SHARED_SECRET"));
        registry.add("labops.ai-copilot.base-url",
                () -> System.getProperty("labops.live-sidecar-url", "http://127.0.0.1:18081"));
        registry.add("labops.ai-copilot.connect-timeout-ms", () -> "3000");
        registry.add("labops.ai-copilot.read-timeout-ms", () -> "15000");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EquipmentRepository equipmentRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private FaultWorkOrderRepository workOrderRepository;

    @Autowired
    private PaymentOrderRepository paymentOrderRepository;

    @Autowired
    private PaymentRequestRepository paymentRequestRepository;

    @Autowired
    private PlatformUserRepository userRepository;

    @Test
    void fullCrossProcessEndToEndAcrossMilpPredictiveMaintenanceTriageAndReconciliation() throws Exception {
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        PlatformUser technician = userRepository.findByUsername("technician").orElseThrow();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MINUTES);

        // 1) 准备两台真实入库设备：高风险重负载电镜 + 健康轻负载色谱仪
        Equipment sem = new Equipment("E2E-SEM-01", "场发射扫描电镜(E2E)", "显微成像", "材料楼 A208");
        sem.setHourlyPriceCents(12_000L);
        Equipment hplc = new Equipment("E2E-HPLC-01", "高效液相色谱仪(E2E)", "分析检测", "化学楼 B315");
        hplc.setHourlyPriceCents(0L);
        equipmentRepository.saveAllAndFlush(List.of(sem, hplc));

        // 为 SEM 写入近期高强度连续超长预约 + 3 条故障工单（其中 1 条未关闭）制造真实高风险特征
        for (int i = 1; i <= 6; i++) {
            Instant start = now.minus(i * 20L, ChronoUnit.HOURS);
            Reservation pastLong = new Reservation(sem, student.getId(), student.getDisplayName(),
                    "连续 6 小时高负载测试 #" + i, start, start.plus(6, ChronoUnit.HOURS), start.plus(1, ChronoUnit.HOURS));
            pastLong.approve();
            pastLong.complete();
            reservationRepository.save(pastLong);
        }
        FaultWorkOrder openFault = new FaultWorkOrder(sem, student.getId(), student.getDisplayName(),
                "电镜真空失压报警", "分子泵报警且高压联锁触发，需紧急停机评估影响", WorkOrderPriority.URGENT);
        FaultWorkOrder resolvedFault1 = new FaultWorkOrder(sem, technician.getId(), technician.getDisplayName(),
                "样品台限位漂移", "回零偏离阈值", WorkOrderPriority.HIGH);
        resolvedFault1.transitionTo(com.arthur.labops.workorder.WorkOrderStatus.RESOLVED);
        FaultWorkOrder resolvedFault2 = new FaultWorkOrder(sem, technician.getId(), technician.getDisplayName(),
                "电子枪高压抖动", "束流不稳定", WorkOrderPriority.HIGH);
        resolvedFault2.transitionTo(com.arthur.labops.workorder.WorkOrderStatus.RESOLVED);
        workOrderRepository.saveAllAndFlush(List.of(openFault, resolvedFault1, resolvedFault2));

        // 为明天排期窗口写入：1 条 PAID 占时段（必须避让）+ 1 条 REFUNDING（绝不阻挡！）
        Instant windowStart = now.plus(1, ChronoUnit.DAYS);
        Instant windowEnd = windowStart.plus(6, ChronoUnit.HOURS);

        Reservation paidSlot = new Reservation(sem, student.getId(), student.getDisplayName(),
                "已付费占时段实验", windowStart, windowStart.plus(2, ChronoUnit.HOURS), now.plus(12, ChronoUnit.HOURS));
        paidSlot.markPaid();
        Reservation refundingSlot = new Reservation(sem, student.getId(), student.getDisplayName(),
                "退款中已释放时段", windowStart.plus(2, ChronoUnit.HOURS), windowStart.plus(4, ChronoUnit.HOURS),
                now.plus(12, ChronoUnit.HOURS));
        refundingSlot.markPaid();
        refundingSlot.beginRefund();
        reservationRepository.saveAllAndFlush(List.of(paidSlot, refundingSlot));

        // 为退款中预约写入支付订单和重试耗尽的 ABANDONED 出站退款请求
        PaymentOrder paidOrder = new PaymentOrder("LF88000001", paidSlot.getId(), sem.getId(), student.getId(), 24_000L);
        paidOrder.applyPayment(24_000L);
        PaymentOrder stuckOrder = new PaymentOrder("LF88000002", refundingSlot.getId(), sem.getId(), student.getId(), 24_000L);
        stuckOrder.applyPayment(24_000L);
        paymentOrderRepository.saveAllAndFlush(List.of(paidOrder, stuckOrder));

        PaymentRequest abandonedRefund = new PaymentRequest(
                stuckOrder.getOrderNo(), stuckOrder.getOrderNo() + ":REF:CANCEL", PaymentTransactionType.REFUND, 24_000L);
        for (int i = 0; i < 8; i++) {
            abandonedRefund.markFailed("channel timeout #" + i);
        }
        paymentRequestRepository.saveAndFlush(abandonedRefund);

        String adminAuth = bearer(mockMvc, objectMapper, "admin", "admin123");
        String techAuth = bearer(mockMvc, objectMapper, "technician", "tech123");

        // === 链路 1：真实调用 SciPy HiGHS MILP 全局最优排期 ===
        String milpBody = objectMapper.writeValueAsString(Map.of(
                "windowStart", windowStart.toString(),
                "windowEnd", windowEnd.toString(),
                "slotMinutes", 30,
                "equipmentIds", List.of(sem.getId()),
                "now", now.toString(),
                "requests", List.of(
                        Map.of("requestId", "SINGLE-2H", "title", "2小时单任务", "durationMinutes", 120, "priorityWeight", 5.0,
                                "earliestStart", windowStart.toString(), "latestEnd", windowStart.plus(4, ChronoUnit.HOURS).toString()),
                        Map.of("requestId", "PAIR-1H-A", "title", "高优短测A", "durationMinutes", 60, "priorityWeight", 4.0,
                                "earliestStart", windowStart.toString(), "latestEnd", windowStart.plus(4, ChronoUnit.HOURS).toString()),
                        Map.of("requestId", "PAIR-1H-B", "title", "高优短测B", "durationMinutes", 60, "priorityWeight", 4.0,
                                "earliestStart", windowStart.toString(), "latestEnd", windowStart.plus(4, ChronoUnit.HOURS).toString()))));

        MvcResult milpRes = mockMvc.perform(post("/api/ai-copilot/schedule/milp-optimize")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(milpBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.solver_engine").value("scipy.optimize.milp (HiGHS)"))
                .andExpect(jsonPath("$.solver_status").value("OPTIMAL"))
                .andExpect(jsonPath("$.scheduled_count").value(2))
                .andReturn();
        JsonNode milpJson = objectMapper.readTree(milpRes.getResponse().getContentAsByteArray());
        // 0-2h 被 PAID 占，2-4h 是 REFUNDING（不占时段），MILP 必须在 2-4h 选权重和 8.0 > 5.0 的 PAIR-1H-A + PAIR-1H-B！
        assertThat(milpJson.get("total_priority_score").asDouble()).isEqualTo(8.0);
        assertThat(milpJson.get("utilization_gain_pct").asDouble()).isGreaterThan(0.0);

        // === 链路 2：真实调用 scikit-learn IsolationForest + scipy.stats.weibull_min 预测性维护 ===
        MvcResult pmRes = mockMvc.perform(get("/api/ai-copilot/equipment/predictive-maintenance")
                        .param("horizonDays", "7")
                        .param("maintenanceDurationMinutes", "120")
                        .param("now", now.toString())
                        .header(HttpHeaders.AUTHORIZATION, techAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_engine").value("scikit-learn IsolationForest + scipy.stats.weibull_min"))
                .andReturn();
        JsonNode pmJson = objectMapper.readTree(pmRes.getResponse().getContentAsByteArray());
        assertThat(pmJson.get("assessments").get(0).get("equipment_code").asText()).isEqualTo("E2E-SEM-01");
        assertThat(pmJson.get("assessments").get(0).get("health_level").asText()).isEqualTo("HIGH_RISK");
        assertThat(pmJson.get("assessments").get(0).get("recommended_maintenance_window").get("is_zero_conflict").asBoolean())
                .isTrue();

        // === 链路 3：真实调用 LangGraph 故障工单分诊 + 退款冲击波 + 人工确认卡 ===
        MvcResult triageRes = mockMvc.perform(post("/api/ai-copilot/workorders/{id}/triage", openFault.getId())
                        .param("now", now.toString())
                        .header(HttpHeaders.AUTHORIZATION, techAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.severity").value("CRITICAL"))
                .andExpect(jsonPath("$.suggested_priority").value("URGENT"))
                .andExpect(jsonPath("$.estimated_total_refund_cents").value(24000))
                .andExpect(jsonPath("$.confirmation_plan.requires_confirmation").value(true))
                .andReturn();
        JsonNode triageJson = objectMapper.readTree(triageRes.getResponse().getContentAsByteArray());
        assertThat(triageJson.get("refunding_reservations_untouched")).hasSize(1);
        assertThat(triageJson.get("occupied_reservations_to_cancel")).hasSize(1);

        // === 链路 4：真实调用多级 yield 流式对账诊断 ===
        MvcResult reconRes = mockMvc.perform(post("/api/ai-copilot/reconciliation/diagnose")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "settlementDate", "2026-12-28",
                                "now", now.toString(),
                                "billLines", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy_count").value(1))
                .andReturn();
        JsonNode reconJson = objectMapper.readTree(reconRes.getResponse().getContentAsByteArray());
        assertThat(reconJson.get("findings").get(0).get("kind").asText())
                .isEqualTo("STUCK_REFUNDING_OUTBOUND_EXHAUSTED");
        assertThat(reconJson.get("findings").get(0).get("equipment_taken_offline").asBoolean()).isFalse();
        assertThat(reconJson.get("confirmation_plan").get("requires_confirmation").asBoolean()).isTrue();
    }
}
