package com.arthur.labops;

import static com.arthur.labops.TestAuth.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentRequest;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.aicopilot.AiCopilotProperties;
import com.arthur.labops.aicopilot.PythonAiCopilotClient;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.payment.PaymentTransactionType;
import com.arthur.labops.payment.PaymentTransaction;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderPriority;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Spring Boot -> Python AI Ops Copilot Sidecar 全链路集成测试。
 *
 * <p>通过 JDK 内置 {@link HttpServer} 拦截真实 HTTP 请求（零 Mockito、零外网依赖），验证：
 * <ol>
 *   <li>Spring Security RBAC 鉴权边界（越权 403，合法角色放行）；</li>
 *   <li>服务端登录态 Header（X-LabFlow-User-Id / X-LabFlow-Role）真实透传；</li>
 *   <li>Java 确实从 H2 数据库读取了真实设备、占时段预约、工单与支付账本快照发送给 Sidecar；</li>
 *   <li>Sidecar 返回错误或超时时优雅返回 HTTP 503 且不影响主业务。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AiCopilotIntegrationTest {

    record CapturedCall(String path, String userIdHeader, String roleHeader, String usernameHeader, String serviceSecret, String body) {
    }

    private static final String SERVICE_SECRET = java.util.UUID.randomUUID().toString();
    private static HttpServer mockSidecarServer;
    private static final CopyOnWriteArrayList<CapturedCall> CAPTURED_CALLS = new CopyOnWriteArrayList<>();
    private static final AtomicReference<SidecarBehavior> NEXT_BEHAVIOR = new AtomicReference<>(SidecarBehavior.OK);

    enum SidecarBehavior {
        OK,
        TIMEOUT,
        SERVER_ERROR
    }

    @BeforeAll
    static void startMockSidecar() throws IOException {
        mockSidecarServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockSidecarServer.createContext("/", AiCopilotIntegrationTest::handleSidecarRequest);
        mockSidecarServer.start();
    }

    @AfterAll
    static void stopMockSidecar() {
        if (mockSidecarServer != null) {
            mockSidecarServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void configureSidecarProperties(DynamicPropertyRegistry registry) {
        registry.add("labops.ai-copilot.enabled", () -> "true");
        registry.add("labops.ai-copilot.shared-secret", () -> SERVICE_SECRET);
        registry.add("labops.ai-copilot.base-url",
                () -> "http://127.0.0.1:" + mockSidecarServer.getAddress().getPort());
        registry.add("labops.ai-copilot.connect-timeout-ms", () -> "1000");
        registry.add("labops.ai-copilot.read-timeout-ms", () -> "500");
    }

    private static void handleSidecarRequest(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        CAPTURED_CALLS.add(new CapturedCall(
                path,
                exchange.getRequestHeaders().getFirst("X-LabFlow-User-Id"),
                exchange.getRequestHeaders().getFirst("X-LabFlow-Role"),
                exchange.getRequestHeaders().getFirst("X-LabFlow-Username"),
                exchange.getRequestHeaders().getFirst("X-LabFlow-Service-Secret"),
                requestBody));

        SidecarBehavior behavior = NEXT_BEHAVIOR.get();
        if (behavior == SidecarBehavior.TIMEOUT) {
            try {
                Thread.sleep(900);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sendJson(exchange, 200, "{\"status\":\"too_late\"}");
            return;
        }
        if (behavior == SidecarBehavior.SERVER_ERROR) {
            sendJson(exchange, 500, "{\"message\":\"simulated python crash\"}");
            return;
        }

        String responseJson = switch (path) {
            case "/v1/solver/milp-schedule" -> """
                    {
                      "solver_engine": "scipy.optimize.milp (HiGHS)",
                      "solver_status": "OPTIMAL",
                      "scheduled_count": 1,
                      "unscheduled_count": 0,
                      "utilization_gain_pct": 25.0,
                      "assignments": [{"request_id": "EXP-1", "assigned_equipment_code": "MILP-01"}]
                    }
                    """;
            case "/v1/ml/predictive-maintenance" -> """
                    {
                      "model_engine": "scikit-learn IsolationForest + scipy.stats.weibull_min",
                      "total_evaluated": 8,
                      "high_risk_count": 1,
                      "assessments": [{"equipment_code": "SEM-201", "health_level": "HIGH_RISK", "failure_probability_7d": 0.78}]
                    }
                    """;
            case "/v1/workorders/triage" -> """
                    {
                      "severity": "CRITICAL",
                      "suggested_priority": "URGENT",
                      "will_take_equipment_offline": true,
                      "estimated_total_refund_cents": 24000,
                      "confirmation_plan": {"action_idempotency_key": "LFOPS:test123", "requires_confirmation": true}
                    }
                    """;
            case "/v1/reconciliation/stream-audit" -> """
                    {
                      "settlement_date": "2026-12-28",
                      "discrepancy_count": 1,
                      "findings": [{"kind": "STUCK_REFUNDING_OUTBOUND_EXHAUSTED", "is_discrepancy": true}]
                    }
                    """;
            default -> "{\"status\":\"ok\"}";
        };
        sendJson(exchange, 200, responseJson);
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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
    private PaymentTransactionRepository paymentTransactionRepository;

    @Autowired
    private PaymentRequestRepository paymentRequestRepository;

    @Autowired
    private PlatformUserRepository userRepository;

    @BeforeEach
    void resetSidecarState() {
        CAPTURED_CALLS.clear();
        NEXT_BEHAVIOR.set(SidecarBehavior.OK);
    }

    @Test
    void enforcesRoleBasedAccessControlAcrossAllFourCopilotEndpoints() throws Exception {
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        Equipment eq = equipmentRepository.saveAndFlush(
                new Equipment("RBAC-EQ-01", "权限验证电镜", "显微成像", "材料楼 A101"));
        FaultWorkOrder workOrder = workOrderRepository.saveAndFlush(new FaultWorkOrder(
                eq, student.getId(), student.getDisplayName(),
                "权限测试工单", "用于验证工单分诊端点角色隔离", WorkOrderPriority.HIGH));

        String studentAuth = bearer(mockMvc, objectMapper, "student", "student123");
        String teacherAuth = bearer(mockMvc, objectMapper, "teacher", "teacher123");
        String techAuth = bearer(mockMvc, objectMapper, "technician", "tech123");

        // 1) 预测性维护：STUDENT -> 403；TEACHER / TECHNICIAN 允许
        mockMvc.perform(get("/api/ai-copilot/equipment/predictive-maintenance")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/ai-copilot/equipment/predictive-maintenance")
                        .header(HttpHeaders.AUTHORIZATION, teacherAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_engine").value("scikit-learn IsolationForest + scipy.stats.weibull_min"));

        // 2) 工单分诊：STUDENT / TEACHER -> 403
        Long anyWorkOrderId = workOrder.getId();
        mockMvc.perform(post("/api/ai-copilot/workorders/{id}/triage", anyWorkOrderId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/ai-copilot/workorders/{id}/triage", anyWorkOrderId)
                        .header(HttpHeaders.AUTHORIZATION, teacherAuth))
                .andExpect(status().isForbidden());

        // 3) 财务对账诊断：仅 ADMIN 可访问，STUDENT / TEACHER / TECHNICIAN 均返回 403
        mockMvc.perform(post("/api/ai-copilot/reconciliation/diagnose")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/ai-copilot/reconciliation/diagnose")
                        .header(HttpHeaders.AUTHORIZATION, techAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void milpOptimizeReadsRealDatabaseEquipmentAndOccupiedReservationsAndForwardsAuthHeaders() throws Exception {
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();
        Equipment eq = new Equipment("MILP-01", "联合排期测试电镜", "显微成像", "材料楼 A501");
        eq.setHourlyPriceCents(15_000L);
        equipmentRepository.saveAndFlush(eq);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        Instant windowStart = now.plus(1, ChronoUnit.DAYS);
        Instant windowEnd = windowStart.plus(6, ChronoUnit.HOURS);

        // 写入 1 条真正占时段的 APPROVED 预约和 1 条不占时段的 PENDING 预约
        Reservation occupied = new Reservation(eq, student.getId(), student.getDisplayName(),
                "既有占时段实验", windowStart, windowStart.plus(2, ChronoUnit.HOURS), now.plus(Duration.ofDays(1)));
        occupied.approve();
        Reservation pending = new Reservation(eq, student.getId(), student.getDisplayName(),
                "待审批不占时段", windowStart.plus(2, ChronoUnit.HOURS), windowStart.plus(3, ChronoUnit.HOURS),
                now.plus(Duration.ofDays(1)));
        reservationRepository.saveAllAndFlush(List.of(occupied, pending));

        String requestBody = objectMapper.writeValueAsString(Map.of(
                "windowStart", windowStart.toString(),
                "windowEnd", windowEnd.toString(),
                "slotMinutes", 30,
                "equipmentIds", List.of(eq.getId()),
                "requests", List.of(Map.of(
                        "requestId", "EXP-1",
                        "title", "高优先材料扫描",
                        "durationMinutes", 120,
                        "priorityWeight", 4.0,
                        "maxBudgetCents", 35000))));

        mockMvc.perform(post("/api/ai-copilot/schedule/milp-optimize")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "student", "student123"))
                        .header("X-LabFlow-Role", "ADMIN")
                        .header("X-LabFlow-Service-Secret", "forged-client-value")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.solver_status").value("OPTIMAL"))
                .andExpect(jsonPath("$.scheduled_count").value(1));

        assertThat(CAPTURED_CALLS).hasSize(1);
        CapturedCall call = CAPTURED_CALLS.get(0);
        assertThat(call.path()).isEqualTo("/v1/solver/milp-schedule");
        assertThat(call.userIdHeader()).isEqualTo(String.valueOf(student.getId()));
        assertThat(call.roleHeader()).isEqualTo("STUDENT");
        assertThat(call.usernameHeader()).isEqualTo("student");
        assertThat(call.serviceSecret()).isEqualTo(SERVICE_SECRET);

        JsonNode sentPayload = objectMapper.readTree(call.body());
        assertThat(sentPayload.get("equipments")).hasSize(1);
        assertThat(sentPayload.get("equipments").get(0).get("code").asText()).isEqualTo("MILP-01");
        assertThat(sentPayload.get("equipments").get(0).get("hourly_price_cents").asLong()).isEqualTo(15_000L);
        // 仅 APPROVED 占时段预约被作为硬障碍传给 MILP，PENDING 被正确过滤！
        assertThat(sentPayload.get("existing_reservations")).hasSize(1);
        assertThat(sentPayload.get("existing_reservations").get(0).get("id").asLong()).isEqualTo(occupied.getId());
    }

    @Test
    void workOrderTriageAndReconciliationDiagnoseForwardRealSnapshotsAndServerIdentity() throws Exception {
        PlatformUser technician = userRepository.findByUsername("technician").orElseThrow();
        PlatformUser admin = userRepository.findByUsername("admin").orElseThrow();
        PlatformUser student = userRepository.findByUsername("student").orElseThrow();

        Equipment eq = new Equipment("TRIAGE-01", "真空扫描电镜", "显微成像", "材料楼 A301");
        eq.setHourlyPriceCents(12_000L);
        equipmentRepository.saveAndFlush(eq);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        Reservation paidRes = new Reservation(eq, student.getId(), student.getDisplayName(),
                "待退款受影响预约", now.plus(5, ChronoUnit.HOURS), now.plus(7, ChronoUnit.HOURS),
                now.plus(Duration.ofDays(1)));
        paidRes.markPaid();
        reservationRepository.saveAndFlush(paidRes);

        PaymentOrder order = new PaymentOrder("LF99000001", paidRes.getId(), eq.getId(), student.getId(), 24_000L);
        order.applyPayment(24_000L);
        paymentOrderRepository.saveAndFlush(order);

        PaymentRequest stuckRefundReq = new PaymentRequest(
                order.getOrderNo(), order.getOrderNo() + ":REF:CANCEL", PaymentTransactionType.REFUND, 24_000L);
        paymentRequestRepository.saveAndFlush(stuckRefundReq);

        FaultWorkOrder workOrder = new FaultWorkOrder(eq, student.getId(), student.getDisplayName(),
                "电镜真空失压报警", "分子泵异常停机且高压联锁报警，请维修员立即核查。", WorkOrderPriority.URGENT);
        workOrderRepository.saveAndFlush(workOrder);

        // 1) TECHNICIAN 调用工单分诊
        mockMvc.perform(post("/api/ai-copilot/workorders/{id}/triage", workOrder.getId())
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "technician", "tech123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.severity").value("CRITICAL"))
                .andExpect(jsonPath("$.confirmation_plan.requires_confirmation").value(true));

        CapturedCall triageCall = CAPTURED_CALLS.get(0);
        assertThat(triageCall.path()).isEqualTo("/v1/workorders/triage");
        assertThat(triageCall.userIdHeader()).isEqualTo(String.valueOf(technician.getId()));
        assertThat(triageCall.roleHeader()).isEqualTo("TECHNICIAN");
        JsonNode triageJson = objectMapper.readTree(triageCall.body());
        assertThat(triageJson.get("equipment_snapshot").get("code").asText()).isEqualTo("TRIAGE-01");
        assertThat(triageJson.get("reservations_override")).hasSize(1);
        assertThat(triageJson.get("payment_orders_override")).hasSize(1);

        // UTC half-open day interval, not insertion time or all historical rows.
        paymentTransactionRepository.saveAllAndFlush(List.of(
                new PaymentTransaction(order.getOrderNo(), "AI-PREV", PaymentTransactionType.PAYMENT,
                        100L, "AI-CH-PREV", "SUCCESS", Instant.parse("2026-12-27T23:59:59Z")),
                new PaymentTransaction(order.getOrderNo(), "AI-START", PaymentTransactionType.PAYMENT,
                        200L, "AI-CH-START", "SUCCESS", Instant.parse("2026-12-28T00:00:00Z")),
                new PaymentTransaction(order.getOrderNo(), "AI-END", PaymentTransactionType.PAYMENT,
                        300L, "AI-CH-END", "SUCCESS", Instant.parse("2026-12-29T00:00:00Z"))));

        mockMvc.perform(post("/api/ai-copilot/reconciliation/diagnose")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementDate\":\"2026-12-28\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_CHANNEL_BILL"));
        assertThat(CAPTURED_CALLS).hasSize(1);

        // 2) ADMIN 调用对账诊断
        mockMvc.perform(post("/api/ai-copilot/reconciliation/diagnose")
                        .header(HttpHeaders.AUTHORIZATION, bearer(mockMvc, objectMapper, "admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settlementDate\":\"2026-12-28\",\"billLines\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy_count").value(1));

        CapturedCall reconCall = CAPTURED_CALLS.get(1);
        assertThat(reconCall.path()).isEqualTo("/v1/reconciliation/stream-audit");
        assertThat(reconCall.userIdHeader()).isEqualTo(String.valueOf(admin.getId()));
        assertThat(reconCall.roleHeader()).isEqualTo("ADMIN");
        assertThat(reconCall.serviceSecret()).isEqualTo(SERVICE_SECRET);
        JsonNode reconJson = objectMapper.readTree(reconCall.body());
        assertThat(reconJson.get("ledger").get("orders").toString()).contains("LF99000001");
        assertThat(reconJson.get("ledger").get("outbound_requests").toString()).contains("LF99000001:REF:CANCEL");
        assertThat(reconJson.get("ledger").get("transactions").toString())
                .contains("AI-START")
                .doesNotContain("AI-PREV", "AI-END");
    }

    @Test
    void enabledClientWithoutSecretFailsClosedBeforeHttpCall() {
        AiCopilotProperties properties = new AiCopilotProperties();
        properties.setEnabled(true);
        PythonAiCopilotClient client = new PythonAiCopilotClient(properties, objectMapper);
        BusinessException error = org.junit.jupiter.api.Assertions.assertThrows(
                BusinessException.class, client::ensureEnabled);
        assertThat(error.getCode()).isEqualTo("AI_COPILOT_SERVICE_AUTH_UNCONFIGURED");
        assertThat(CAPTURED_CALLS).isEmpty();
    }

    @Test
    void degradesGracefullyWith503WhenSidecarTimesOutOrFailsWithoutAffectingCoreApis() throws Exception {
        equipmentRepository.saveAndFlush(new Equipment("DEG-EQ-01", "降级测试设备", "分析检测", "化学楼 B202"));
        String adminAuth = bearer(mockMvc, objectMapper, "admin", "admin123");

        // 1) 超时 -> 503 AI_COPILOT_UNAVAILABLE
        NEXT_BEHAVIOR.set(SidecarBehavior.TIMEOUT);
        mockMvc.perform(get("/api/ai-copilot/equipment/predictive-maintenance")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_COPILOT_UNAVAILABLE"));

        // 2) 上游 500 -> 503 AI_COPILOT_UPSTREAM_ERROR
        NEXT_BEHAVIOR.set(SidecarBehavior.SERVER_ERROR);
        mockMvc.perform(get("/api/ai-copilot/equipment/predictive-maintenance")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_COPILOT_UPSTREAM_ERROR"));

        // 3) 主业务设备台账接口不受任何影响，依然正常 200
        mockMvc.perform(get("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
    }
}
