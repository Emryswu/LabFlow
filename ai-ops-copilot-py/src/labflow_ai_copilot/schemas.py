"""Pydantic v2 领域模型与接口契约（1:1 对齐 LabFlow Java 后端语义）."""

from __future__ import annotations

from datetime import date, datetime
from enum import StrEnum
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator


class UserRole(StrEnum):
    """对齐 com.arthur.labops.user.UserRole."""

    STUDENT = "STUDENT"
    TEACHER = "TEACHER"
    TECHNICIAN = "TECHNICIAN"
    ADMIN = "ADMIN"


class EquipmentStatus(StrEnum):
    """对齐 com.arthur.labops.equipment.EquipmentStatus."""

    AVAILABLE = "AVAILABLE"
    IN_USE = "IN_USE"
    MAINTENANCE = "MAINTENANCE"
    RETIRED = "RETIRED"


class ReservationStatus(StrEnum):
    """对齐 com.arthur.labops.reservation.ReservationStatus."""

    PENDING = "PENDING"
    APPROVED = "APPROVED"
    AWAITING_PAYMENT = "AWAITING_PAYMENT"
    PAID = "PAID"
    REFUNDING = "REFUNDING"
    REJECTED = "REJECTED"
    CANCELLED = "CANCELLED"
    EXPIRED = "EXPIRED"
    COMPLETED = "COMPLETED"


class PaymentOrderStatus(StrEnum):
    """对齐 com.arthur.labops.payment.PaymentOrderStatus."""

    AWAITING_PAYMENT = "AWAITING_PAYMENT"
    PAID = "PAID"
    REFUND_DUE = "REFUND_DUE"
    PARTIALLY_REFUNDED = "PARTIALLY_REFUNDED"
    REFUNDED = "REFUNDED"
    CLOSED = "CLOSED"


class PaymentRequestStatus(StrEnum):
    """对齐 com.arthur.labops.payment.PaymentRequestStatus."""

    PENDING = "PENDING"
    SENT = "SENT"
    FAILED = "FAILED"
    ABANDONED = "ABANDONED"
    OBSOLETE = "OBSOLETE"


class PaymentTransactionType(StrEnum):
    """对齐 com.arthur.labops.payment.PaymentTransactionType."""

    PAYMENT = "PAYMENT"
    REFUND = "REFUND"


class WorkOrderCategory(StrEnum):
    """对齐 com.arthur.labops.workorder.WorkOrderCategory."""

    FAULT = "FAULT"
    PAYMENT_DISCREPANCY = "PAYMENT_DISCREPANCY"


class WorkOrderPriority(StrEnum):
    """对齐 com.arthur.labops.workorder.WorkOrderPriority."""

    LOW = "LOW"
    MEDIUM = "MEDIUM"
    HIGH = "HIGH"
    URGENT = "URGENT"


class WorkOrderStatus(StrEnum):
    """对齐 com.arthur.labops.workorder.WorkOrderStatus."""

    SUBMITTED = "SUBMITTED"
    ASSIGNED = "ASSIGNED"
    IN_PROGRESS = "IN_PROGRESS"
    RESOLVED = "RESOLVED"
    CLOSED = "CLOSED"
    CANCELLED = "CANCELLED"


class FaultSeverity(StrEnum):
    """AI 故障分诊严重等级."""

    CRITICAL = "CRITICAL"
    HIGH = "HIGH"
    NORMAL = "NORMAL"


class ReconcileFindingKind(StrEnum):
    """T+1 流式对账与差账根因分类."""

    CALLBACK_LOST_CHANNEL_SUCCESS = "CALLBACK_LOST_CHANNEL_SUCCESS"
    NON_SUCCESS_IGNORED_OK = "NON_SUCCESS_IGNORED_OK"
    STUCK_REFUNDING_OUTBOUND_EXHAUSTED = "STUCK_REFUNDING_OUTBOUND_EXHAUSTED"
    LATE_REFUND_AFTER_START = "LATE_REFUND_AFTER_START"
    AMOUNT_MISMATCH = "AMOUNT_MISMATCH"
    MISSING_IN_CHANNEL = "MISSING_IN_CHANNEL"
    STATUS_MISMATCH = "STATUS_MISMATCH"


class ConfirmationRiskLevel(StrEnum):
    """Human-in-the-Loop 高危写操作风险级别."""

    MEDIUM = "MEDIUM"
    HIGH = "HIGH"
    CRITICAL = "CRITICAL"


class CopilotIntent(StrEnum):
    """LangGraph 智能运维状态图支持的业务意图."""

    FAULT_TRIAGE = "FAULT_TRIAGE"
    SLOT_RECOMMEND = "SLOT_RECOMMEND"
    PAYMENT_RECONCILE = "PAYMENT_RECONCILE"


class ActorContext(BaseModel):
    """服务端鉴权注入的操作人上下文（绝不接受请求体伪造身份）."""

    model_config = ConfigDict(frozen=True)

    user_id: int = Field(gt=0)
    username: str = Field(min_length=1, max_length=64)
    display_name: str = Field(min_length=1, max_length=64)
    role: UserRole


class AuditRecord(BaseModel):
    """对齐 LabFlow 操作审计结构."""

    actor_id: int
    actor_role: UserRole
    action: str
    target_type: str
    target_id: str | None = None
    outcome: str
    duration_ms: float = Field(ge=0.0)
    detail: str = ""
    recorded_at: datetime


class EquipmentSnapshot(BaseModel):
    """设备台账快照（对齐 EquipmentResponse）."""

    id: int = Field(gt=0)
    code: str
    name: str
    category: str = "通用设备"
    location: str = "未知位置"
    manufacturer: str = ""
    model: str = ""
    responsible_person: str = ""
    status: EquipmentStatus = EquipmentStatus.AVAILABLE
    hourly_price_cents: int = Field(default=0, ge=0)
    is_degraded_fallback: bool = False


class ReservationSnapshot(BaseModel):
    """预约快照（对齐 ReservationResponse）."""

    id: int = Field(gt=0)
    equipment_id: int = Field(gt=0)
    requester_id: int = Field(gt=0)
    requester_name: str
    purpose: str = ""
    start_time: datetime
    end_time: datetime
    status: ReservationStatus
    payment_deadline: datetime | None = None

    @model_validator(mode="after")
    def _validate_interval(self) -> ReservationSnapshot:
        if self.end_time <= self.start_time:
            raise ValueError("预约结束时间必须晚于开始时间")
        return self


class ReservationConflictView(BaseModel):
    """冲突预约视图（对齐 ReservationConflict；学生视角下他人姓名强制为 None）."""

    id: int
    start_time: datetime
    end_time: datetime
    status: ReservationStatus
    requester_name: str | None = None


class PaymentOrderSnapshot(BaseModel):
    """支付订单快照（对齐 PaymentOrder）."""

    order_no: str
    reservation_id: int = Field(gt=0)
    equipment_id: int = Field(gt=0)
    payer_id: int = Field(gt=0)
    amount_cents: int = Field(ge=0)
    paid_cents: int = Field(default=0, ge=0)
    refunded_cents: int = Field(default=0, ge=0)
    status: PaymentOrderStatus

    @property
    def refundable_cents(self) -> int:
        return max(0, self.paid_cents - self.refunded_cents)

    @property
    def outstanding_cents(self) -> int:
        return max(0, self.amount_cents - self.paid_cents)


class PaymentRequestSnapshot(BaseModel):
    """出站支付/退款请求快照（对齐 payment_requests 表）."""

    idempotency_key: str
    order_no: str
    type: PaymentTransactionType
    amount_cents: int = Field(gt=0)
    status: PaymentRequestStatus
    attempts: int = Field(default=0, ge=0)
    channel_attempt: int = Field(default=0, ge=0)
    last_error: str | None = None


class LocalTransactionRecord(BaseModel):
    """本地支付流水记录（对齐 payment_transactions 表）."""

    order_no: str
    idempotency_key: str
    type: PaymentTransactionType
    amount_cents: int = Field(gt=0)
    channel_txn_id: str
    status: str = "SUCCESS"
    occurred_at: datetime


class ChannelBillEntry(BaseModel):
    """渠道 T+1 账单条目（对齐 ChannelEntry / ChannelBillFile）."""

    channel_txn_id: str
    order_no: str
    type: PaymentTransactionType
    amount_cents: int = Field(gt=0)
    status: str
    occurred_at: datetime


class WorkOrderInput(BaseModel):
    """故障报修分诊请求体（拒绝在 body 中声明 reporter_id/role，身份来自 Header）."""

    model_config = ConfigDict(extra="forbid")

    equipment_id: int = Field(gt=0)
    title: str = Field(min_length=2, max_length=120)
    description: str = Field(min_length=4, max_length=2000)
    now: datetime | None = None
    equipment_snapshot: EquipmentSnapshot | None = None
    reservations_override: list[ReservationSnapshot] | None = None
    payment_orders_override: list[PaymentOrderSnapshot] | None = None


class ImpactedReservationItem(BaseModel):
    """报修下线对单条预约的影响分析项."""

    reservation_id: int
    status: ReservationStatus
    start_time: datetime
    end_time: datetime
    requester_name: str | None = None
    holds_calendar_slot: bool
    will_be_cancelled: bool
    estimated_refund_cents: int = Field(default=0, ge=0)
    note: str


class WorkOrderTriageResult(BaseModel):
    """故障报修智能分诊与冲击波评估结果."""

    equipment: EquipmentSnapshot
    severity: FaultSeverity
    suggested_priority: WorkOrderPriority
    suspected_components: list[str]
    safety_checklist: list[str]
    will_take_equipment_offline: bool
    occupied_reservations_to_cancel: list[ImpactedReservationItem]
    pending_reservations_affected: list[ImpactedReservationItem]
    refunding_reservations_untouched: list[ImpactedReservationItem]
    estimated_total_refund_cents: int = Field(ge=0)
    degraded_warnings: list[str] = Field(default_factory=list)
    ops_brief: str = ""
    confirmation_plan: ConfirmationPlanCard | None = None
    audit_trail: list[AuditRecord] = Field(default_factory=list)


class SlotRecommendRequest(BaseModel):
    """冲突感知的无冲突排期推荐请求体."""

    model_config = ConfigDict(extra="forbid")

    equipment_id: int = Field(gt=0)
    desired_start: datetime
    desired_end: datetime
    window_start: datetime | None = None
    window_end: datetime | None = None
    max_suggestions: int = Field(default=5, ge=1, le=20)
    step_minutes: int = Field(default=30, ge=5, le=120)
    now: datetime | None = None
    equipment_snapshot: EquipmentSnapshot | None = None
    reservations_override: list[ReservationSnapshot] | None = None

    @model_validator(mode="after")
    def _validate_desired_range(self) -> SlotRecommendRequest:
        if self.desired_end <= self.desired_start:
            raise ValueError("desired_end 必须晚于 desired_start")
        return self


class SlotRecommendation(BaseModel):
    """单个无冲突候选预约槽位."""

    start_time: datetime
    end_time: datetime
    billed_minutes: int = Field(ge=0)
    estimated_amount_cents: int = Field(ge=0)
    is_free: bool
    payment_window_deadline_if_approved_now: datetime | None = None
    payment_window_note: str


class SlotRecommendResult(BaseModel):
    """冲突感知排期推荐与精确计费结果."""

    equipment: EquipmentSnapshot
    desired_start: datetime
    desired_end: datetime
    desired_amount_cents: int = Field(ge=0)
    desired_has_conflict: bool
    conflicts_with: list[ReservationConflictView]
    user_active_quota_used: int = Field(ge=0)
    user_quota_limit: int = Field(default=20, gt=0)
    recommendations: list[SlotRecommendation]
    degraded_warnings: list[str] = Field(default_factory=list)
    ops_brief: str = ""
    audit_trail: list[AuditRecord] = Field(default_factory=list)


class LedgerRecord(BaseModel):
    """对账请求可携带的本地单据包."""

    orders: list[PaymentOrderSnapshot] = Field(default_factory=list)
    transactions: list[LocalTransactionRecord] = Field(default_factory=list)
    outbound_requests: list[PaymentRequestSnapshot] = Field(default_factory=list)
    reservations: list[ReservationSnapshot] = Field(default_factory=list)


class ReconcileFinding(BaseModel):
    """单条流式对账发现与根因诊断."""

    kind: ReconcileFindingKind
    is_discrepancy: bool
    order_no: str
    discrepancy_key: str | None = None
    channel_net_cents: int = 0
    local_net_cents: int = 0
    delta_cents: int = 0
    idempotency_key: str | None = None
    intent_meaning: str | None = None
    root_cause: str
    recommended_sop: str
    affects_user_quota: bool = False
    equipment_taken_offline: bool = False


class ReconcileAuditRequest(BaseModel):
    """T+1 账单流式对账请求（支持传入 JSONL/CSV 行，不传时使用演示沙箱账单）."""

    model_config = ConfigDict(extra="forbid")

    settlement_date: str = Field(default="2026-12-28", pattern=r"^\d{4}-\d{2}-\d{2}$")
    bill_lines: list[str] | None = None
    ledger: LedgerRecord | None = None
    now: datetime | None = None

    @field_validator("settlement_date")
    @classmethod
    def validate_settlement_date(cls, value: str) -> str:
        date.fromisoformat(value)
        return value


class ReconcileAuditResult(BaseModel):
    """T+1 流式对账审计与差账诊断结果."""

    settlement_date: str
    total_bill_lines_processed: int = Field(ge=0)
    discrepancy_count: int = Field(ge=0)
    ignored_non_success_count: int = Field(ge=0)
    findings: list[ReconcileFinding]
    ops_brief: str = ""
    confirmation_plan: ConfirmationPlanCard | None = None
    audit_trail: list[AuditRecord] = Field(default_factory=list)


class ConfirmationPlanCard(BaseModel):
    """Human-in-the-Loop 高危写操作确认卡片（绝不静默执行写操作）."""

    action_idempotency_key: str
    operation: str
    target_type: str
    target_id: str
    risk_level: ConfirmationRiskLevel
    requires_confirmation: bool = True
    impact_summary: str
    affected_items: list[str] = Field(default_factory=list)
    confirmation_prompt: str
    safety_guardrail_note: str = (
        "AI 副驾驶仅生成结构化变更方案，不直接调用写接口；请人工核对后携带幂等键确认执行。"
    )


class CopilotRunRequest(BaseModel):
    """统一 LangGraph Copilot 执行/流式推送请求."""

    model_config = ConfigDict(extra="forbid")

    intent: CopilotIntent
    now: datetime | None = None
    work_order: WorkOrderInput | None = None
    slot_request: SlotRecommendRequest | None = None
    reconcile_request: ReconcileAuditRequest | None = None


class CopilotRunResponse(BaseModel):
    """统一 LangGraph Copilot 执行结果."""

    intent: CopilotIntent
    route_taken: str
    forbidden: bool = False
    error_code: str | None = None
    error_message: str | None = None
    payload: dict[str, Any] = Field(default_factory=dict)
    ops_brief: str = ""
    confirmation_plan: ConfirmationPlanCard | None = None
    audit_trail: list[AuditRecord] = Field(default_factory=list)


# =============================================================================
# 科学计算与机器学习扩展契约：MILP 全局排期引擎 + 孤立森林/威布尔预测性维护
# =============================================================================


class MaintenanceWindow(BaseModel):
    """设备计划维护窗口（半开区间 `[start_time, end_time)`，排期求解器视作硬障碍）."""

    equipment_id: int = Field(gt=0)
    start_time: datetime
    end_time: datetime
    reason: str = "计划维护"

    @model_validator(mode="after")
    def _validate_range(self) -> MaintenanceWindow:
        if self.end_time <= self.start_time:
            raise ValueError("维护窗口结束时间必须晚于开始时间")
        return self


class BatchExperimentRequest(BaseModel):
    """批量实验排期单条需求（用于 0-1 MILP 全局最优排班）."""

    model_config = ConfigDict(extra="forbid")

    request_id: str = Field(min_length=1, max_length=64)
    title: str = Field(min_length=1, max_length=160)
    duration_minutes: int = Field(gt=0, le=720)
    priority_weight: float = Field(default=1.0, gt=0.0, le=100.0)
    candidate_equipment_ids: list[int] = Field(default_factory=list)
    required_category: str | None = None
    earliest_start: datetime | None = None
    latest_end: datetime | None = None
    max_budget_cents: int | None = Field(default=None, ge=0)

    @model_validator(mode="after")
    def _validate_window(self) -> BatchExperimentRequest:
        if (
            self.earliest_start is not None
            and self.latest_end is not None
            and self.latest_end <= self.earliest_start
        ):
            raise ValueError("latest_end 必须晚于 earliest_start")
        return self


class MilpScheduleRequest(BaseModel):
    """基于 SciPy HiGHS MILP 的批量实验室排期全局最优求解请求."""

    model_config = ConfigDict(extra="forbid")

    now: datetime | None = None
    window_start: datetime
    window_end: datetime
    slot_minutes: int = Field(default=30, ge=15, le=60)
    equipments: list[EquipmentSnapshot] = Field(min_length=1)
    existing_reservations: list[ReservationSnapshot] = Field(default_factory=list)
    maintenance_windows: list[MaintenanceWindow] = Field(default_factory=list)
    requests: list[BatchExperimentRequest] = Field(min_length=1, max_length=100)

    @model_validator(mode="after")
    def _validate_horizon(self) -> MilpScheduleRequest:
        if self.window_end <= self.window_start:
            raise ValueError("window_end 必须晚于 window_start")
        return self


class MilpAssignment(BaseModel):
    """MILP 求解器产出的单条实验最优排期结果."""

    request_id: str
    title: str
    assigned_equipment_id: int
    assigned_equipment_code: str
    assigned_equipment_name: str
    recommended_start: datetime
    recommended_end: datetime
    duration_minutes: int = Field(gt=0)
    billed_minutes: int = Field(ge=0)
    estimated_cost_cents: int = Field(ge=0)
    priority_weight: float = Field(gt=0.0)


class UnscheduledRequestItem(BaseModel):
    """未能排入的实验申请与根因诊断."""

    request_id: str
    title: str
    reason: str


class MilpScheduleResult(BaseModel):
    """MILP 全局排期最优求解报告."""

    solver_engine: str = "scipy.optimize.milp (HiGHS)"
    solver_status: str
    objective_value: float
    solve_time_ms: float = Field(ge=0.0)
    slot_minutes: int
    total_requests: int = Field(ge=0)
    scheduled_count: int = Field(ge=0)
    unscheduled_count: int = Field(ge=0)
    total_priority_score: float = Field(ge=0.0)
    total_estimated_cost_cents: int = Field(ge=0)
    baseline_utilization_pct: float = Field(ge=0.0, le=100.0)
    optimized_utilization_pct: float = Field(ge=0.0, le=100.0)
    utilization_gain_pct: float
    assignments: list[MilpAssignment]
    unscheduled: list[UnscheduledRequestItem]
    audit_trail: list[AuditRecord] = Field(default_factory=list)


class EquipmentHealthLevel(StrEnum):
    """设备预测性维护健康等级."""

    HEALTHY = "HEALTHY"
    WATCH = "WATCH"
    HIGH_RISK = "HIGH_RISK"


class EquipmentTelemetryInput(BaseModel):
    """单台设备的运营负载与故障可靠性特征向量（由 Java 实时聚合数据库快照提供）."""

    model_config = ConfigDict(extra="forbid")

    equipment: EquipmentSnapshot
    utilization_7d_ratio: float = Field(default=0.0, ge=0.0, le=1.0)
    long_session_count_30d: int = Field(default=0, ge=0)
    fault_work_order_count_90d: int = Field(default=0, ge=0)
    open_fault_work_orders: int = Field(default=0, ge=0)
    mtbf_hours: float = Field(default=720.0, gt=0.0)
    hours_since_last_maintenance: float = Field(default=48.0, ge=0.0)
    abnormal_cancel_refund_count_30d: int = Field(default=0, ge=0)
    upcoming_reservations: list[ReservationSnapshot] = Field(default_factory=list)


class PredictiveMaintenanceRequest(BaseModel):
    """基于 IsolationForest + Weibull 风险率的设备异常检测与预测性维护请求."""

    model_config = ConfigDict(extra="forbid")

    now: datetime | None = None
    horizon_days: int = Field(default=7, ge=1, le=30)
    maintenance_duration_minutes: int = Field(default=120, ge=30, le=720)
    equipments: list[EquipmentTelemetryInput] = Field(min_length=1)


class MaintenanceWindowRecommendation(BaseModel):
    """结合未来占时段日历自动计算的最佳预防性维护窗口."""

    recommended_start: datetime
    recommended_end: datetime
    is_zero_conflict: bool
    conflicting_occupied_count: int = Field(ge=0)
    estimated_refund_impact_cents: int = Field(ge=0)
    note: str


class EquipmentRiskAssessment(BaseModel):
    """单台设备的无监督异常得分、7 天故障风险概率与预防性维护建议."""

    equipment_id: int
    equipment_code: str
    equipment_name: str
    category: str
    current_status: EquipmentStatus
    health_level: EquipmentHealthLevel
    isolation_forest_raw_score: float
    anomaly_score: float = Field(ge=0.0, le=1.0)
    weibull_shape_k: float = Field(gt=0.0)
    weibull_scale_hours: float = Field(gt=0.0)
    weibull_conditional_failure_prob: float = Field(ge=0.0, le=1.0)
    failure_probability_7d: float = Field(ge=0.0, le=1.0)
    risk_factors: list[str]
    recommended_action: str
    recommended_maintenance_window: MaintenanceWindowRecommendation | None = None


class PredictiveMaintenanceResult(BaseModel):
    """全实验室设备预测性维护与异常检测评估报告."""

    model_engine: str = "scikit-learn IsolationForest + scipy.stats.weibull_min"
    evaluated_at: datetime
    horizon_days: int
    total_evaluated: int = Field(ge=0)
    high_risk_count: int = Field(ge=0)
    watch_count: int = Field(ge=0)
    healthy_count: int = Field(ge=0)
    assessments: list[EquipmentRiskAssessment]
    audit_trail: list[AuditRecord] = Field(default_factory=list)
