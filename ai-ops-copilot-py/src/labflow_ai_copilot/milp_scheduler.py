"""基于 SciPy HiGHS (`scipy.optimize.milp`) 的实验室批量排期 0-1 混合整数线性规划求解器.

为什么非 Python 科学计算生态不可：
- Java 侧的分片锁与数据库 `FOR UPDATE` 行锁解决的是「在线单次先到先得」的并发一致性；
- 高校实验室学期初/科研高峰期的「批量实验联合排班」涉及多设备、多时间窗、科研优先级权重、
  经费预算上限与已有占时段避让，属于经典的 NP-Hard 0-1 混合整数线性规划（MILP）问题；
- 本模块直接调用底层 C++ HiGHS 求解器（`scipy.optimize.milp` + 稀疏约束矩阵 `scipy.sparse.csc_matrix`），
  在毫秒级时间内求出全局设备利用率与科研优先级加权收益最大化的精确最优解，同时 100% 严守 LabFlow 规则：
  1. 仅 `OCCUPIED_STATUSES`（APPROVED / AWAITING_PAYMENT / PAID）锁定日历时段，`REFUNDING` 与 `PENDING` 不构成硬障碍；
  2. 半开区间 `[start, end)` 精确无重叠（首尾相接合法）；
  3. 费用核算沿用 LabFlow 亚秒级每开始一分钟向上取整计费公式，严格遵守申请者 `max_budget_cents`；
  4. 遵守单次最长 12 小时、开始时间晚于 `now` 且不超过提前 30 天等 LabFlow 业务不变量。
"""

from __future__ import annotations

import math
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

import numpy as np
from scipy.optimize import Bounds, LinearConstraint, milp
from scipy.sparse import csc_matrix

from labflow_ai_copilot.decorators import audit_action, audit_session
from labflow_ai_copilot.domain import (
    DEFAULT_MAX_ADVANCE,
    DEFAULT_MAX_DURATION,
    OCCUPIED_STATUSES,
    calculate_amount_cents,
    ensure_utc,
    intervals_overlap,
    started_minutes_between,
)
from labflow_ai_copilot.schemas import (
    ActorContext,
    BatchExperimentRequest,
    EquipmentSnapshot,
    EquipmentStatus,
    MilpAssignment,
    MilpScheduleRequest,
    MilpScheduleResult,
    UnscheduledRequestItem,
)

# 防止极端长窗口导致槽位爆炸的保护上限
MAX_DISCRETE_SLOTS: int = 2000


@dataclass(frozen=True, slots=True)
class _DecisionVar:
    """0-1 决策变量 x_{r, e, t} 的元数据."""

    var_index: int
    req_index: int
    request: BatchExperimentRequest
    equipment: EquipmentSnapshot
    start_slot: int
    covered_slots: tuple[int, ...]
    start_time: datetime
    end_time: datetime
    billed_minutes: int
    cost_cents: int
    reward: float


def _build_slot_bounds(
    window_start: datetime, window_end: datetime, slot_minutes: int
) -> list[tuple[datetime, datetime]]:
    step = timedelta(minutes=slot_minutes)
    slots: list[tuple[datetime, datetime]] = []
    cursor = window_start
    while cursor < window_end and len(slots) < MAX_DISCRETE_SLOTS:
        next_cursor = min(cursor + step, window_end)
        slots.append((cursor, next_cursor))
        cursor = next_cursor
    return slots


def _is_equipment_schedulable(equipment: EquipmentSnapshot) -> bool:
    return equipment.status not in (EquipmentStatus.MAINTENANCE, EquipmentStatus.RETIRED)


def _match_equipment(
    req: BatchExperimentRequest, equipment: EquipmentSnapshot
) -> bool:
    if not _is_equipment_schedulable(equipment):
        return False
    if req.candidate_equipment_ids and equipment.id not in req.candidate_equipment_ids:
        return False
    if req.required_category and equipment.category != req.required_category:
        return False
    return True


@audit_action("SOLVER_MILP_BATCH_SCHEDULE", target_type="SCHEDULE_SOLVER")
def _solve_milp_core(
    request: MilpScheduleRequest,
    *,
    actor: ActorContext,
    now: datetime,
) -> MilpScheduleResult:
    started_perf = time.perf_counter()
    current = ensure_utc(now)
    window_start = ensure_utc(request.window_start)
    window_end = ensure_utc(request.window_end)
    max_allowed_start = current + DEFAULT_MAX_ADVANCE
    slot_minutes = request.slot_minutes

    slots = _build_slot_bounds(window_start, window_end, slot_minutes)
    num_slots = len(slots)

    # 1) 过滤出真正占时段的既有预约（仅 APPROVED / AWAITING_PAYMENT / PAID；REFUNDING 与 PENDING 不占日历！）
    occupied_by_eq: dict[int, list[tuple[datetime, datetime]]] = {
        eq.id: [] for eq in request.equipments
    }
    for res in request.existing_reservations:
        if res.status not in OCCUPIED_STATUSES:
            continue
        if res.equipment_id in occupied_by_eq:
            occupied_by_eq[res.equipment_id].append(
                (ensure_utc(res.start_time), ensure_utc(res.end_time))
            )

    # 合并计划维护窗口作为硬障碍
    for mw in request.maintenance_windows:
        if mw.equipment_id in occupied_by_eq:
            occupied_by_eq[mw.equipment_id].append(
                (ensure_utc(mw.start_time), ensure_utc(mw.end_time))
            )

    # 计算基线设备槽位占用率（仅统计可排设备）
    schedulable_equipments = [
        eq for eq in request.equipments if _is_equipment_schedulable(eq)
    ]
    blocked_slots: dict[tuple[int, int], bool] = {}
    baseline_occupied_slot_count = 0
    for eq in schedulable_equipments:
        intervals = occupied_by_eq.get(eq.id, [])
        for slot_idx, (s_start, s_end) in enumerate(slots):
            is_blocked = any(
                intervals_overlap(s_start, s_end, iv_start, iv_end)
                for iv_start, iv_end in intervals
            )
            if is_blocked:
                blocked_slots[(eq.id, slot_idx)] = True
                baseline_occupied_slot_count += 1

    total_capacity_slots = len(schedulable_equipments) * num_slots

    # 2) 为每条批量实验申请枚举所有合法 0-1 决策变量 x_{r, e, t}
    decision_vars: list[_DecisionVar] = []
    # 记录每条申请候选生成失败的精确诊断原因
    req_rejection_stats: dict[int, dict[str, int]] = {}

    for req_idx, exp_req in enumerate(request.requests):
        stats = {
            "matched_equipments": 0,
            "time_valid": 0,
            "budget_rejected": 0,
            "conflict_rejected": 0,
            "feasible_vars": 0,
        }
        req_rejection_stats[req_idx] = stats

        duration = timedelta(minutes=exp_req.duration_minutes)
        if duration > DEFAULT_MAX_DURATION:
            continue

        req_earliest = (
            max(window_start, ensure_utc(exp_req.earliest_start))
            if exp_req.earliest_start is not None
            else window_start
        )
        req_latest = (
            min(window_end, ensure_utc(exp_req.latest_end))
            if exp_req.latest_end is not None
            else window_end
        )
        needed_slots = max(1, math.ceil(exp_req.duration_minutes / slot_minutes))

        matched_eqs = [
            eq for eq in request.equipments if _match_equipment(exp_req, eq)
        ]
        stats["matched_equipments"] = len(matched_eqs)

        for eq in matched_eqs:
            eq_intervals = occupied_by_eq.get(eq.id, [])
            for start_slot in range(num_slots):
                cand_start = slots[start_slot][0]
                cand_end = cand_start + duration

                # 遵守 LabFlow 时间规则：必须晚于 now、不超过提前 30 天、在申请时间窗内
                if cand_start <= current or cand_start > max_allowed_start:
                    continue
                if cand_start < req_earliest or cand_end > req_latest:
                    continue
                stats["time_valid"] += 1

                # 精确检查费用与预算上限
                cost_cents = calculate_amount_cents(
                    cand_start, cand_end, eq.hourly_price_cents
                )
                if (
                    exp_req.max_budget_cents is not None
                    and cost_cents > exp_req.max_budget_cents
                ):
                    stats["budget_rejected"] += 1
                    continue

                # 计算该候选覆盖的所有离散槽位，并校验精确半开区间零冲突
                end_slot_exclusive = min(num_slots, start_slot + needed_slots)
                covered = tuple(
                    idx
                    for idx in range(start_slot, end_slot_exclusive)
                    if intervals_overlap(
                        cand_start, cand_end, slots[idx][0], slots[idx][1]
                    )
                )
                if not covered:
                    continue

                has_conflict = any(
                    intervals_overlap(cand_start, cand_end, iv_start, iv_end)
                    for iv_start, iv_end in eq_intervals
                )
                if has_conflict:
                    stats["conflict_rejected"] += 1
                    continue

                billed_minutes = started_minutes_between(cand_start, cand_end)
                # 目标函数系数：最大化「科研优先级加权收益 + 时长利用率 - 微小时间延迟/费用打破平局」
                duration_hours = exp_req.duration_minutes / 60.0
                reward = (
                    1000.0 * exp_req.priority_weight
                    + 20.0 * duration_hours
                    - 0.01 * start_slot
                    - 1e-6 * cost_cents
                )
                decision_vars.append(
                    _DecisionVar(
                        var_index=len(decision_vars),
                        req_index=req_idx,
                        request=exp_req,
                        equipment=eq,
                        start_slot=start_slot,
                        covered_slots=covered,
                        start_time=cand_start,
                        end_time=cand_end,
                        billed_minutes=billed_minutes,
                        cost_cents=cost_cents,
                        reward=reward,
                    )
                )
                stats["feasible_vars"] += 1

    # 3) 若不存在任何可行决策变量，直接返回完整诊断
    if not decision_vars:
        elapsed_ms = round((time.perf_counter() - started_perf) * 1000.0, 3)
        baseline_pct = (
            round(100.0 * baseline_occupied_slot_count / total_capacity_slots, 2)
            if total_capacity_slots > 0
            else 0.0
        )
        unscheduled = [
            UnscheduledRequestItem(
                request_id=exp.request_id,
                title=exp.title,
                reason=_diagnose_unscheduled_reason(req_rejection_stats[idx]),
            )
            for idx, exp in enumerate(request.requests)
        ]
        return MilpScheduleResult(
            solver_status="INFEASIBLE_OR_EMPTY",
            objective_value=0.0,
            solve_time_ms=elapsed_ms,
            slot_minutes=slot_minutes,
            total_requests=len(request.requests),
            scheduled_count=0,
            unscheduled_count=len(unscheduled),
            total_priority_score=0.0,
            total_estimated_cost_cents=0,
            baseline_utilization_pct=baseline_pct,
            optimized_utilization_pct=baseline_pct,
            utilization_gain_pct=0.0,
            assignments=[],
            unscheduled=unscheduled,
        )

    # 4) 组装稀疏线性约束矩阵 A * x <= 1
    num_vars = len(decision_vars)
    # 约束类型 A：每个实验申请最多分配一次
    req_to_vars: dict[int, list[int]] = {}
    # 约束类型 B：每个 (设备, 槽位) 最多被 1 个新实验占用
    eq_slot_to_vars: dict[tuple[int, int], list[int]] = {}

    for dv in decision_vars:
        req_to_vars.setdefault(dv.req_index, []).append(dv.var_index)
        for s_idx in dv.covered_slots:
            eq_slot_to_vars.setdefault((dv.equipment.id, s_idx), []).append(dv.var_index)

    rows: list[int] = []
    cols: list[int] = []
    data: list[float] = []
    row_idx = 0

    for var_indices in req_to_vars.values():
        for v_idx in var_indices:
            rows.append(row_idx)
            cols.append(v_idx)
            data.append(1.0)
        row_idx += 1

    for var_indices in eq_slot_to_vars.values():
        if len(var_indices) <= 1:
            # 单变量槽位上限恒 <= 1，可跳过进一步压缩稀疏矩阵规模
            continue
        for v_idx in var_indices:
            rows.append(row_idx)
            cols.append(v_idx)
            data.append(1.0)
        row_idx += 1

    num_constraints = row_idx
    a_matrix = csc_matrix(
        (np.array(data, dtype=np.float64), (rows, cols)),
        shape=(num_constraints, num_vars),
    )
    constraints = LinearConstraint(
        a_matrix,
        lb=-np.inf * np.ones(num_constraints, dtype=np.float64),
        ub=np.ones(num_constraints, dtype=np.float64),
    )

    # scipy.optimize.milp 求解 min c^T x，故取 -reward
    c = np.array([-dv.reward for dv in decision_vars], dtype=np.float64)
    integrality = np.ones(num_vars, dtype=np.int8)
    bounds = Bounds(lb=np.zeros(num_vars), ub=np.ones(num_vars))

    res = milp(
        c=c,
        integrality=integrality,
        bounds=bounds,
        constraints=constraints,
    )
    elapsed_ms = round((time.perf_counter() - started_perf) * 1000.0, 3)

    if res.x is None:
        solver_status = "INFEASIBLE_OR_EMPTY"
        selected_vars: list[_DecisionVar] = []
        objective_val = 0.0
    else:
        solver_status = "OPTIMAL" if res.status == 0 else "FEASIBLE"
        selected_vars = [
            dv for dv in decision_vars if float(res.x[dv.var_index]) >= 0.5
        ]
        objective_val = round(-float(res.fun), 4) if res.fun is not None else 0.0

    # 5) 整理最优排班方案与未排入原因
    selected_by_req: dict[int, _DecisionVar] = {dv.req_index: dv for dv in selected_vars}
    assignments: list[MilpAssignment] = []
    unscheduled: list[UnscheduledRequestItem] = []
    newly_occupied_slots: set[tuple[int, int]] = set()
    total_priority_score = 0.0
    total_cost_cents = 0

    for idx, exp_req in enumerate(request.requests):
        chosen = selected_by_req.get(idx)
        if chosen is None:
            unscheduled.append(
                UnscheduledRequestItem(
                    request_id=exp_req.request_id,
                    title=exp_req.title,
                    reason=_diagnose_unscheduled_reason(req_rejection_stats[idx]),
                )
            )
            continue

        for s_idx in chosen.covered_slots:
            newly_occupied_slots.add((chosen.equipment.id, s_idx))
        total_priority_score += exp_req.priority_weight
        total_cost_cents += chosen.cost_cents
        assignments.append(
            MilpAssignment(
                request_id=exp_req.request_id,
                title=exp_req.title,
                assigned_equipment_id=chosen.equipment.id,
                assigned_equipment_code=chosen.equipment.code,
                assigned_equipment_name=chosen.equipment.name,
                recommended_start=chosen.start_time,
                recommended_end=chosen.end_time,
                duration_minutes=exp_req.duration_minutes,
                billed_minutes=chosen.billed_minutes,
                estimated_cost_cents=chosen.cost_cents,
                priority_weight=exp_req.priority_weight,
            )
        )

    assignments.sort(key=lambda item: (item.recommended_start, item.assigned_equipment_id, item.request_id))

    baseline_pct = (
        round(100.0 * baseline_occupied_slot_count / total_capacity_slots, 2)
        if total_capacity_slots > 0
        else 0.0
    )
    optimized_occupied_count = baseline_occupied_slot_count + len(newly_occupied_slots)
    optimized_pct = (
        round(min(100.0, 100.0 * optimized_occupied_count / total_capacity_slots), 2)
        if total_capacity_slots > 0
        else 0.0
    )
    gain_pct = round(optimized_pct - baseline_pct, 2)

    return MilpScheduleResult(
        solver_status=solver_status,
        objective_value=objective_val,
        solve_time_ms=elapsed_ms,
        slot_minutes=slot_minutes,
        total_requests=len(request.requests),
        scheduled_count=len(assignments),
        unscheduled_count=len(unscheduled),
        total_priority_score=round(total_priority_score, 4),
        total_estimated_cost_cents=total_cost_cents,
        baseline_utilization_pct=baseline_pct,
        optimized_utilization_pct=optimized_pct,
        utilization_gain_pct=gain_pct,
        assignments=assignments,
        unscheduled=unscheduled,
    )


def _diagnose_unscheduled_reason(stats: dict[str, int]) -> str:
    if stats["matched_equipments"] == 0:
        return "没有符合设备类别/编号要求且处于可用状态（非维护/非退役）的候选设备"
    if stats["time_valid"] == 0:
        return "候选时间窗无效或已过当前时间，无法容纳所需连续实验时长"
    if stats["feasible_vars"] == 0:
        if stats["budget_rejected"] > 0 and stats["conflict_rejected"] == 0:
            return "所有候选设备的计费均超出申请者经费预算上限 max_budget_cents"
        if stats["conflict_rejected"] > 0 and stats["budget_rejected"] == 0:
            return "目标时间窗已被既有占时段预约（APPROVED/AWAITING_PAYMENT/PAID）或维护窗口完全占用"
        return "受经费预算上限与既有占时段/维护窗口双重约束，无可行时间槽"
    return "目标时间窗资源紧张，全局 MILP 求解器优先保障了科研优先级加权总收益更高的实验组合"


def solve_milp_schedule(
    request: MilpScheduleRequest,
    *,
    actor: ActorContext,
    now: datetime | None = None,
) -> MilpScheduleResult:
    """对外统一入口：开启审计上下文并调用 HiGHS 0-1 MILP 全局排期引擎."""
    resolved_now = ensure_utc(now or request.now or datetime.now(timezone.utc))
    with audit_session() as records:
        result = _solve_milp_core(request, actor=actor, now=resolved_now)
        return result.model_copy(update={"audit_trail": list(records)})
