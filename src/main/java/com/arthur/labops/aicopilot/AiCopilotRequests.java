package com.arthur.labops.aicopilot;

import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Java Spring Boot 对外暴露的 AI Copilot 请求 DTO 集合。
 */
public final class AiCopilotRequests {

    private AiCopilotRequests() {
    }

    public record MaintenanceWindowItem(
            @NotNull(message = "维护窗口设备编号不能为空")
            Long equipmentId,
            @NotNull(message = "维护窗口开始时间不能为空")
            Instant startTime,
            @NotNull(message = "维护窗口结束时间不能为空")
            Instant endTime,
            @Size(max = 120, message = "维护原因长度不能超过 120")
            String reason) {
    }

    public record BatchExperimentItem(
            @NotBlank(message = "实验申请编号不能为空")
            @Size(max = 64, message = "实验申请编号长度不能超过 64")
            String requestId,
            @NotBlank(message = "实验标题不能为空")
            @Size(max = 160, message = "实验标题长度不能超过 160")
            String title,
            @NotNull(message = "实验所需时长不能为空")
            @Min(value = 1, message = "单次实验时长至少为 1 分钟")
            @Max(value = 720, message = "单次实验时长不能超过 720 分钟（12 小时）")
            Integer durationMinutes,
            @DecimalMin(value = "0.1", message = "科研优先级权重必须大于 0")
            @DecimalMax(value = "100.0", message = "科研优先级权重不能超过 100")
            Double priorityWeight,
            List<Long> candidateEquipmentIds,
            @Size(max = 50, message = "设备类别长度不能超过 50")
            String requiredCategory,
            Instant earliestStart,
            Instant latestEnd,
            @Min(value = 0, message = "经费预算不能为负数")
            Long maxBudgetCents) {
    }

    public record MilpOptimizeRequest(
            @NotNull(message = "规划窗口开始时间不能为空")
            Instant windowStart,
            @NotNull(message = "规划窗口结束时间不能为空")
            Instant windowEnd,
            @Min(value = 15, message = "时间槽粒度最小为 15 分钟")
            @Max(value = 60, message = "时间槽粒度最大为 60 分钟")
            Integer slotMinutes,
            List<Long> equipmentIds,
            @Valid
            List<MaintenanceWindowItem> maintenanceWindows,
            @NotEmpty(message = "待排期实验列表不能为空")
            @Size(max = 100, message = "单次批量排期最多支持 100 条实验申请")
            @Valid
            List<BatchExperimentItem> requests,
            Instant now) {
    }

    public record ReconciliationDiagnoseRequest(
            @Pattern(regexp = "^\\d{4}-\\d{2}-\\d{2}$", message = "账期日期格式必须为 yyyy-MM-dd")
            String settlementDate,
            List<String> billLines,
            Instant now) {
    }
}
