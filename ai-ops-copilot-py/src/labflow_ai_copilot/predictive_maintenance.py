"""基于 `scikit-learn` `IsolationForest` + `scipy.stats.weibull_min` 的设备异常检测与预测性维护引擎.

为什么非 Python 机器学习与科学计算生态不可：
- Java 主业务库仅维护静态枚举状态（AVAILABLE / IN_USE / MAINTENANCE / RETIRED），
  缺乏多维遥测/负载特征的无监督离群点检测与可靠性工程寿命分布拟合；
- 本模块使用：
  1. `numpy` 构造并标准化 6 维设备运营负载与故障特征矩阵；
  2. `sklearn.ensemble.IsolationForest` 识别偏离稳态集群的高危异常设备（无监督离群得分）；
  3. `scipy.stats.weibull_min` 威布尔分布生存函数计算条件失效率：
     `P(fail in [t0, t0 + delta_t] | T > t0) = 1 - S(t0 + delta_t) / S(t0)`；
  4. 结合每台设备未来 7 天的真实占时段日历（仅 `APPROVED`/`AWAITING_PAYMENT`/`PAID` 占时段，
     `REFUNDING`/`PENDING` 不算占用障碍），自动搜寻「零冲突」或「退款冲击最小」的最佳预防性维护窗口！
"""

from __future__ import annotations

import math
from datetime import datetime, timedelta, timezone

import numpy as np
from scipy.stats import weibull_min
from sklearn.ensemble import IsolationForest

from labflow_ai_copilot.decorators import audit_action, audit_session, require_roles
from labflow_ai_copilot.domain import (
    OCCUPIED_STATUSES,
    calculate_amount_cents,
    ensure_utc,
    intervals_overlap,
)
from labflow_ai_copilot.schemas import (
    ActorContext,
    EquipmentHealthLevel,
    EquipmentRiskAssessment,
    EquipmentStatus,
    EquipmentTelemetryInput,
    MaintenanceWindowRecommendation,
    PredictiveMaintenanceRequest,
    PredictiveMaintenanceResult,
    ReservationStatus,
    UserRole,
)

# 稳态实验室设备先验参考基线（6维特征：
# [utilization_7d_ratio, long_session_count_30d, fault_work_order_count_90d,
#  failure_rate_per_1000h, hours_since_last_maintenance, abnormal_cancel_refund_count_30d]）
# 用于保障小规模实验室（如 2~8 台设备）训练 IsolationForest 时拥有稳定的正常簇边界。
_HEALTHY_REFERENCE_CLUSTER: np.ndarray = np.array(
    [
        [0.18, 0.0, 0.0, 1000.0 / 900.0, 36.0, 0.0],
        [0.25, 1.0, 0.0, 1000.0 / 850.0, 60.0, 0.0],
        [0.32, 1.0, 0.0, 1000.0 / 800.0, 72.0, 0.0],
        [0.28, 0.0, 0.0, 1000.0 / 760.0, 96.0, 1.0],
        [0.40, 2.0, 0.0, 1000.0 / 720.0, 120.0, 0.0],
        [0.35, 1.0, 1.0, 1000.0 / 680.0, 84.0, 0.0],
        [0.22, 0.0, 0.0, 1000.0 / 920.0, 48.0, 0.0],
        [0.45, 2.0, 0.0, 1000.0 / 740.0, 110.0, 1.0],
        [0.30, 1.0, 0.0, 1000.0 / 820.0, 64.0, 0.0],
        [0.38, 1.0, 1.0, 1000.0 / 700.0, 100.0, 1.0],
        [0.15, 0.0, 0.0, 1000.0 / 960.0, 24.0, 0.0],
        [0.42, 2.0, 0.0, 1000.0 / 750.0, 90.0, 0.0],
    ],
    dtype=np.float64,
)


def _extract_feature_row(item: EquipmentTelemetryInput) -> list[float]:
    failure_rate_per_1000h = 1000.0 / max(item.mtbf_hours, 1.0)
    return [
        float(item.utilization_7d_ratio),
        float(item.long_session_count_30d),
        float(item.fault_work_order_count_90d + item.open_fault_work_orders * 2),
        float(failure_rate_per_1000h),
        float(item.hours_since_last_maintenance),
        float(item.abnormal_cancel_refund_count_30d),
    ]


def _weibull_conditional_failure_prob(
    item: EquipmentTelemetryInput, horizon_days: int
) -> tuple[float, float, float]:
    """使用 scipy.stats.weibull_min 生存函数计算未来 horizon_days 天的条件故障概率.

    形状参数 k > 1 刻画机械/光学/真空部件的疲劳磨损递增失效率（IFR）；
    尺度参数 lambda 随历史 MTBF、负载饱和度与故障频次动态缩放。
    """
    # 负载越高、超长连续运行越多，老化斜率 k 越陡峭
    shape_k = min(
        2.8,
        1.45
        + 0.65 * item.utilization_7d_ratio
        + 0.06 * min(item.long_session_count_30d, 10),
    )
    # 尺度参数受 MTBF 和近 90 天故障次数约束
    fault_penalty = 1.0 + 0.35 * item.fault_work_order_count_90d + 0.25 * item.abnormal_cancel_refund_count_30d
    scale_hours = max(24.0, item.mtbf_hours / fault_penalty)

    t0 = max(0.0, item.hours_since_last_maintenance)
    delta_t = float(horizon_days * 24)

    surv_t0 = float(weibull_min.sf(t0, c=shape_k, scale=scale_hours))
    surv_t1 = float(weibull_min.sf(t0 + delta_t, c=shape_k, scale=scale_hours))

    if surv_t0 <= 1e-12:
        cond_prob = 0.99
    else:
        cond_prob = max(0.0, min(0.99, 1.0 - (surv_t1 / surv_t0)))

    return round(shape_k, 3), round(scale_hours, 2), round(cond_prob, 4)


def _find_best_maintenance_window(
    item: EquipmentTelemetryInput,
    *,
    now: datetime,
    horizon_days: int,
    duration_minutes: int,
) -> MaintenanceWindowRecommendation | None:
    if item.equipment.status == EquipmentStatus.RETIRED:
        return None

    current = ensure_utc(now)
    duration = timedelta(minutes=duration_minutes)
    step = timedelta(minutes=30)

    # 从 now + 1 小时后的下一个半点开始扫描
    start_cursor = current + timedelta(hours=1)
    minute_mod = start_cursor.minute % 30
    if minute_mod != 0 or start_cursor.second != 0 or start_cursor.microsecond != 0:
        add_min = 30 - minute_mod if minute_mod != 0 else 30
        start_cursor = start_cursor.replace(second=0, microsecond=0) + timedelta(
            minutes=add_min
        )
    search_end = current + timedelta(days=horizon_days)

    occupied = [
        res
        for res in item.upcoming_reservations
        if res.equipment_id == item.equipment.id and res.status in OCCUPIED_STATUSES
    ]

    best_window: tuple[int, int, datetime, datetime] | None = None
    # 扫描步数上限防止过长循环（最多扫描 7*48 = 336 个半点槽）
    cursor = start_cursor
    steps_scanned = 0
    while cursor + duration <= search_end and steps_scanned < 400:
        cand_end = cursor + duration
        conflicts = [
            res
            for res in occupied
            if intervals_overlap(cursor, cand_end, res.start_time, res.end_time)
        ]
        if not conflicts:
            return MaintenanceWindowRecommendation(
                recommended_start=cursor,
                recommended_end=cand_end,
                is_zero_conflict=True,
                conflicting_occupied_count=0,
                estimated_refund_impact_cents=0,
                note="零冲突空闲维护窗：该时段无 APPROVED/AWAITING_PAYMENT/PAID 占时段预约，可直接停机检修零退款冲击。",
            )

        refund_impact = sum(
            calculate_amount_cents(
                res.start_time, res.end_time, item.equipment.hourly_price_cents
            )
            for res in conflicts
            if res.status == ReservationStatus.PAID
        )
        candidate_tuple = (refund_impact, len(conflicts), cursor, cand_end)
        if best_window is None or candidate_tuple < best_window:
            best_window = candidate_tuple

        cursor += step
        steps_scanned += 1

    if best_window is None:
        fallback_start = start_cursor
        fallback_end = start_cursor + duration
        return MaintenanceWindowRecommendation(
            recommended_start=fallback_start,
            recommended_end=fallback_end,
            is_zero_conflict=True,
            conflicting_occupied_count=0,
            estimated_refund_impact_cents=0,
            note="窗口内暂无未来预约记录，可按建议时段直接安排预防性维护。",
        )

    min_refund, min_conflicts, win_start, win_end = best_window
    return MaintenanceWindowRecommendation(
        recommended_start=win_start,
        recommended_end=win_end,
        is_zero_conflict=False,
        conflicting_occupied_count=min_conflicts,
        estimated_refund_impact_cents=min_refund,
        note=(
            f"未来 {horizon_days} 天无完全空闲时段，已挑选退款冲击最小维护窗："
            f"仅涉及 {min_conflicts} 条占时段预约，预计最大退款影响 {min_refund} 分。"
        ),
    )


def _describe_risk_factors(
    item: EquipmentTelemetryInput, anomaly_score: float, weibull_prob: float
) -> list[str]:
    factors: list[str] = []
    if item.open_fault_work_orders > 0:
        factors.append(f"存在 {item.open_fault_work_orders} 条未关闭的真实故障工单（FAULT）")
    if item.utilization_7d_ratio >= 0.70:
        factors.append(f"近 7 天排期饱和度高达 {item.utilization_7d_ratio * 100:.1f}%，处于持续高负荷运转")
    if item.long_session_count_30d >= 4:
        factors.append(f"近 30 天出现 {item.long_session_count_30d} 次连续超长运行（>=4h），热疲劳风险升高")
    if item.fault_work_order_count_90d >= 2:
        factors.append(f"近 90 天累计发生 {item.fault_work_order_count_90d} 次故障报修，MTBF 降至 {item.mtbf_hours:.1f}h")
    if item.abnormal_cancel_refund_count_30d >= 2:
        factors.append(f"近 30 天发生 {item.abnormal_cancel_refund_count_30d} 次异常取消/退款波动")
    if item.hours_since_last_maintenance >= 300.0:
        factors.append(f"距上次维护已累计运行 {item.hours_since_last_maintenance:.0f} 小时，接近威布尔磨损拐点")
    if anomaly_score >= 0.60:
        factors.append(f"IsolationForest 孤立森林检出多维特征显著离群（anomaly_score={anomaly_score:.2f}）")
    if weibull_prob >= 0.45:
        factors.append(f"Weibull 威布尔条件失效率模型预测近期失效概率偏高（{weibull_prob * 100:.1f}%）")
    if not factors:
        factors.append("多维负载、MTBF 与故障历史均处于实验室健康稳态分布区间")
    return factors


@require_roles(
    UserRole.TEACHER,
    UserRole.TECHNICIAN,
    UserRole.ADMIN,
    action_name="ML_PREDICTIVE_MAINTENANCE",
)
@audit_action("ML_PREDICTIVE_MAINTENANCE", target_type="EQUIPMENT_FLEET")
def _evaluate_fleet_core(
    request: PredictiveMaintenanceRequest,
    *,
    actor: ActorContext,
    now: datetime,
) -> PredictiveMaintenanceResult:
    current = ensure_utc(now)
    items = request.equipments

    # 1) 构建 numpy 特征矩阵并与稳态先验参考簇联合标准化
    observed_matrix = np.array(
        [_extract_feature_row(item) for item in items], dtype=np.float64
    )
    combined_matrix = np.vstack([_HEALTHY_REFERENCE_CLUSTER, observed_matrix])

    col_mean = combined_matrix.mean(axis=0)
    col_std = combined_matrix.std(axis=0)
    safe_std = np.where(col_std < 1e-9, 1.0, col_std)
    scaled_combined = (combined_matrix - col_mean) / safe_std
    scaled_observed = scaled_combined[len(_HEALTHY_REFERENCE_CLUSTER) :]

    # 2) 使用 scikit-learn IsolationForest 计算无监督异常偏离得分
    iso_forest = IsolationForest(
        n_estimators=100,
        contamination="auto",
        random_state=42,
    )
    iso_forest.fit(scaled_combined)
    raw_scores = iso_forest.decision_function(scaled_observed)

    assessments: list[EquipmentRiskAssessment] = []
    for idx, item in enumerate(items):
        raw_score = float(raw_scores[idx])
        # decision_function 越负越异常，经 Sigmoid 映射至 [0, 1]（raw=0 -> ~0.5, raw=-0.25 -> ~0.85）
        anomaly_score = round(1.0 / (1.0 + math.exp(8.0 * raw_score)), 4)

        shape_k, scale_hours, weibull_prob = _weibull_conditional_failure_prob(
            item, request.horizon_days
        )

        # 融合威布尔条件失效概率、孤立森林无监督离群得分与实时故障工单状态
        open_fault_boost = 0.25 if item.open_fault_work_orders > 0 else 0.0
        status_boost = 0.15 if item.equipment.status == EquipmentStatus.MAINTENANCE else 0.0
        combined_prob = min(
            0.99,
            max(
                0.01,
                0.55 * weibull_prob + 0.45 * anomaly_score + open_fault_boost + status_boost,
            ),
        )
        combined_prob = round(combined_prob, 4)

        if (
            combined_prob >= 0.55
            or anomaly_score >= 0.65
            or item.open_fault_work_orders > 0
        ):
            health_level = EquipmentHealthLevel.HIGH_RISK
            recommended_action = (
                "高风险预警：建议立即安排维修员巡检并锁定推荐预防性维护窗口，避免实验中途宕机引发批量退款。"
            )
        elif combined_prob >= 0.30 or anomaly_score >= 0.45:
            health_level = EquipmentHealthLevel.WATCH
            recommended_action = (
                "重点关注：建议在推荐的零冲突窗口内执行常规校准与易损件点检，控制连续超长预约频次。"
            )
        else:
            health_level = EquipmentHealthLevel.HEALTHY
            recommended_action = "运行健康：维持常规日检即可，无需提前停机维护。"

        maintenance_window = _find_best_maintenance_window(
            item,
            now=current,
            horizon_days=request.horizon_days,
            duration_minutes=request.maintenance_duration_minutes,
        )
        risk_factors = _describe_risk_factors(item, anomaly_score, weibull_prob)

        assessments.append(
            EquipmentRiskAssessment(
                equipment_id=item.equipment.id,
                equipment_code=item.equipment.code,
                equipment_name=item.equipment.name,
                category=item.equipment.category,
                current_status=item.equipment.status,
                health_level=health_level,
                isolation_forest_raw_score=round(raw_score, 4),
                anomaly_score=anomaly_score,
                weibull_shape_k=shape_k,
                weibull_scale_hours=scale_hours,
                weibull_conditional_failure_prob=weibull_prob,
                failure_probability_7d=combined_prob,
                risk_factors=risk_factors,
                recommended_action=recommended_action,
                recommended_maintenance_window=maintenance_window,
            )
        )

    # 按未来 7 天故障风险概率降序排列，高危设备置顶
    assessments.sort(
        key=lambda a: (-a.failure_probability_7d, -a.anomaly_score, a.equipment_id)
    )

    high_risk_count = sum(
        1 for a in assessments if a.health_level == EquipmentHealthLevel.HIGH_RISK
    )
    watch_count = sum(
        1 for a in assessments if a.health_level == EquipmentHealthLevel.WATCH
    )
    healthy_count = sum(
        1 for a in assessments if a.health_level == EquipmentHealthLevel.HEALTHY
    )

    return PredictiveMaintenanceResult(
        evaluated_at=current,
        horizon_days=request.horizon_days,
        total_evaluated=len(assessments),
        high_risk_count=high_risk_count,
        watch_count=watch_count,
        healthy_count=healthy_count,
        assessments=assessments,
    )


def evaluate_predictive_maintenance(
    request: PredictiveMaintenanceRequest,
    *,
    actor: ActorContext,
    now: datetime | None = None,
) -> PredictiveMaintenanceResult:
    """对外统一入口：鉴权、开启审计会话并运行 IsolationForest + Weibull 风险预测."""
    resolved_now = ensure_utc(now or request.now or datetime.now(timezone.utc))
    with audit_session() as records:
        result = _evaluate_fleet_core(request, actor=actor, now=resolved_now)
        return result.model_copy(update={"audit_trail": list(records)})
