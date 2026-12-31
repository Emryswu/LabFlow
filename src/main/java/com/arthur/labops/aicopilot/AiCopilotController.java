package com.arthur.labops.aicopilot;

import java.time.Instant;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.arthur.labops.aicopilot.AiCopilotRequests.MilpOptimizeRequest;
import com.arthur.labops.aicopilot.AiCopilotRequests.ReconciliationDiagnoseRequest;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.Valid;

/**
 * LabFlow AI Ops Copilot 跨语言集成网关接口。
 *
 * <p>仅负责读取真实业务快照并调用 Python 科学计算/ML/LangGraph 微服务返回结构化决策建议，
 * 绝不绕过原有的预约分片锁或工单/资金状态机写路径。
 */
@RestController
@RequestMapping("/api/ai-copilot")
public class AiCopilotController {

    private final AiCopilotService aiCopilotService;

    public AiCopilotController(AiCopilotService aiCopilotService) {
        this.aiCopilotService = aiCopilotService;
    }

    @PostMapping("/schedule/milp-optimize")
    public JsonNode optimizeBatchSchedule(@Valid @RequestBody MilpOptimizeRequest request) {
        return aiCopilotService.optimizeBatchSchedule(request);
    }

    @GetMapping("/equipment/predictive-maintenance")
    public JsonNode evaluatePredictiveMaintenance(
            @RequestParam(defaultValue = "7") int horizonDays,
            @RequestParam(defaultValue = "120") int maintenanceDurationMinutes,
            @RequestParam(required = false) Instant now) {
        return aiCopilotService.evaluatePredictiveMaintenance(horizonDays, maintenanceDurationMinutes, now);
    }

    @PostMapping("/workorders/{workOrderId}/triage")
    public JsonNode triageWorkOrder(
            @PathVariable Long workOrderId,
            @RequestParam(required = false) Instant now) {
        return aiCopilotService.triageWorkOrder(workOrderId, now);
    }

    @PostMapping("/reconciliation/diagnose")
    public JsonNode diagnoseReconciliation(
            @Valid @RequestBody(required = false) ReconciliationDiagnoseRequest request) {
        return aiCopilotService.diagnoseReconciliation(request);
    }
}
