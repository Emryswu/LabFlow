package com.arthur.labops.aicopilot;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.arthur.labops.aicopilot.AiCopilotRequests.MilpOptimizeRequest;
import com.arthur.labops.aicopilot.AiCopilotRequests.ReconciliationDiagnoseRequest;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * AI Ops Copilot 跨语言编排服务。
 *
 * <p>刻意不标注 {@code @Transactional}：先通过 {@link AiCopilotSnapshotReader} 完成极短只读查库并释放
 * 数据库连接，再在事务之外调用 {@link PythonAiCopilotClient} 发起外部 HTTP 请求，严守「临界区无外部 IO」架构红线。
 */
@Service
public class AiCopilotService {

    private final CurrentUserService currentUserService;
    private final AiCopilotSnapshotReader snapshotReader;
    private final PythonAiCopilotClient pythonClient;
    private final Clock clock;

    @Autowired
    public AiCopilotService(CurrentUserService currentUserService,
                            AiCopilotSnapshotReader snapshotReader,
                            PythonAiCopilotClient pythonClient) {
        this(currentUserService, snapshotReader, pythonClient, Clock.systemUTC());
    }

    AiCopilotService(CurrentUserService currentUserService,
                     AiCopilotSnapshotReader snapshotReader,
                     PythonAiCopilotClient pythonClient,
                     Clock clock) {
        this.currentUserService = currentUserService;
        this.snapshotReader = snapshotReader;
        this.pythonClient = pythonClient;
        this.clock = clock;
    }

    public JsonNode optimizeBatchSchedule(MilpOptimizeRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        pythonClient.ensureEnabled();
        Instant effectiveNow = request.now() != null ? request.now() : clock.instant();
        Map<String, Object> payload = snapshotReader.loadMilpSchedulePayload(request, effectiveNow);
        return pythonClient.postJson("/v1/solver/milp-schedule", actor, payload);
    }

    public JsonNode evaluatePredictiveMaintenance(int horizonDays, int maintenanceDurationMinutes, Instant nowOverride) {
        if (horizonDays < 1 || horizonDays > 30) {
            throw BusinessException.badRequest("INVALID_HORIZON_DAYS", "预测时间跨度须在 1 到 30 天之间");
        }
        if (maintenanceDurationMinutes < 30 || maintenanceDurationMinutes > 720) {
            throw BusinessException.badRequest("INVALID_MAINTENANCE_DURATION", "维护窗口时长须在 30 到 720 分钟之间");
        }
        PlatformUser actor = currentUserService.getRequiredUser();
        pythonClient.ensureEnabled();
        Instant effectiveNow = nowOverride != null ? nowOverride : clock.instant();
        Map<String, Object> payload = snapshotReader.loadPredictiveMaintenancePayload(
                horizonDays, maintenanceDurationMinutes, effectiveNow);
        return pythonClient.postJson("/v1/ml/predictive-maintenance", actor, payload);
    }

    public JsonNode triageWorkOrder(Long workOrderId, Instant nowOverride) {
        PlatformUser actor = currentUserService.getRequiredUser();
        pythonClient.ensureEnabled();
        Instant effectiveNow = nowOverride != null ? nowOverride : clock.instant();
        Map<String, Object> payload = snapshotReader.loadWorkOrderTriagePayload(workOrderId, effectiveNow);
        return pythonClient.postJson("/v1/workorders/triage", actor, payload);
    }

    public JsonNode diagnoseReconciliation(ReconciliationDiagnoseRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        pythonClient.ensureEnabled();
        Instant effectiveNow = (request != null && request.now() != null) ? request.now() : clock.instant();
        Map<String, Object> payload = snapshotReader.loadReconciliationDiagnosePayload(request, effectiveNow);
        return pythonClient.postJson("/v1/reconciliation/stream-audit", actor, payload);
    }
}
