"""SciPy HiGHS MILP 批量排期求解器 + scikit-learn IsolationForest / Weibull 预测性维护单测."""

from __future__ import annotations

import os

from datetime import datetime, timezone

import pytest
from fastapi.testclient import TestClient

from labflow_ai_copilot.app import create_app
from labflow_ai_copilot.domain import intervals_overlap
from labflow_ai_copilot.milp_scheduler import solve_milp_schedule
from labflow_ai_copilot.predictive_maintenance import evaluate_predictive_maintenance
from labflow_ai_copilot.schemas import (
    ActorContext,
    BatchExperimentRequest,
    EquipmentHealthLevel,
    EquipmentSnapshot,
    EquipmentStatus,
    EquipmentTelemetryInput,
    MaintenanceWindow,
    MilpScheduleRequest,
    PredictiveMaintenanceRequest,
    ReservationSnapshot,
    ReservationStatus,
    UserRole,
)

NOW = datetime(2026, 12, 29, 8, 0, tzinfo=timezone.utc)
ADMIN = ActorContext(user_id=1, username="admin", display_name="管理员", role=UserRole.ADMIN)
TECH = ActorContext(user_id=3, username="technician", display_name="陈工", role=UserRole.TECHNICIAN)
STUDENT = ActorContext(user_id=5, username="student", display_name="林知夏", role=UserRole.STUDENT)


def _sample_equipments() -> list[EquipmentSnapshot]:
    return [
        EquipmentSnapshot(
            id=1,
            code="SEM-201",
            name="场发射扫描电子显微镜",
            category="显微成像",
            location="材料楼 A208",
            status=EquipmentStatus.AVAILABLE,
            hourly_price_cents=12_000,
        ),
        EquipmentSnapshot(
            id=2,
            code="HPLC-105",
            name="高效液相色谱仪",
            category="分析检测",
            location="化学楼 B315",
            status=EquipmentStatus.AVAILABLE,
            hourly_price_cents=0,
        ),
        EquipmentSnapshot(
            id=3,
            code="XRD-302",
            name="X 射线衍射仪",
            category="结构分析",
            location="材料楼 A112",
            status=EquipmentStatus.MAINTENANCE,
            hourly_price_cents=8_000,
        ),
    ]


class TestMilpScheduler:
    """验证 SciPy HiGHS 0-1 MILP 全局排期约束、最优性与 LabFlow 业务规则一致性."""

    def test_respects_occupied_slots_and_ignores_refunding_and_pending(self) -> None:
        equipments = _sample_equipments()
        existing = [
            # PAID 占时段：09:00-11:00 必须避让
            ReservationSnapshot(
                id=101,
                equipment_id=1,
                requester_id=5,
                requester_name="林知夏",
                purpose="已支付电镜实验",
                start_time=datetime(2026, 12, 30, 9, 0, tzinfo=timezone.utc),
                end_time=datetime(2026, 12, 30, 11, 0, tzinfo=timezone.utc),
                status=ReservationStatus.PAID,
            ),
            # REFUNDING 不占时段：11:00-13:00 必须可被 MILP 合法分配！
            ReservationSnapshot(
                id=102,
                equipment_id=1,
                requester_id=6,
                requester_name="王同学",
                purpose="退款中不应阻挡日历",
                start_time=datetime(2026, 12, 30, 11, 0, tzinfo=timezone.utc),
                end_time=datetime(2026, 12, 30, 13, 0, tzinfo=timezone.utc),
                status=ReservationStatus.REFUNDING,
            ),
            # PENDING 未审批也不占时段：13:00-14:00 可用
            ReservationSnapshot(
                id=103,
                equipment_id=1,
                requester_id=7,
                requester_name="李同学",
                purpose="待审批占位",
                start_time=datetime(2026, 12, 30, 13, 0, tzinfo=timezone.utc),
                end_time=datetime(2026, 12, 30, 14, 0, tzinfo=timezone.utc),
                status=ReservationStatus.PENDING,
            ),
        ]
        req = MilpScheduleRequest(
            now=NOW,
            window_start=datetime(2026, 12, 30, 9, 0, tzinfo=timezone.utc),
            window_end=datetime(2026, 12, 30, 15, 0, tzinfo=timezone.utc),
            slot_minutes=30,
            equipments=equipments,
            existing_reservations=existing,
            requests=[
                BatchExperimentRequest(
                    request_id="EXP-A",
                    title="高优先级材料断面扫描",
                    duration_minutes=120,
                    priority_weight=5.0,
                    candidate_equipment_ids=[1],
                    earliest_start=datetime(2026, 12, 30, 9, 0, tzinfo=timezone.utc),
                    latest_end=datetime(2026, 12, 30, 13, 0, tzinfo=timezone.utc),
                ),
                BatchExperimentRequest(
                    request_id="EXP-B",
                    title="常规电镜形貌复测",
                    duration_minutes=120,
                    priority_weight=2.0,
                    candidate_equipment_ids=[1],
                    earliest_start=datetime(2026, 12, 30, 11, 0, tzinfo=timezone.utc),
                    latest_end=datetime(2026, 12, 30, 15, 0, tzinfo=timezone.utc),
                ),
            ],
        )

        result = solve_milp_schedule(req, actor=ADMIN, now=NOW)
        assert result.solver_status == "OPTIMAL"
        assert result.scheduled_count == 2
        assert result.unscheduled_count == 0
        assert result.utilization_gain_pct > 0

        by_id = {a.request_id: a for a in result.assignments}
        # EXP-A 只能在 11:00-13:00（正好证明 REFUNDING 不阻挡且避开了 09:00-11:00 PAID）
        assert by_id["EXP-A"].recommended_start == datetime(2026, 12, 30, 11, 0, tzinfo=timezone.utc)
        assert by_id["EXP-A"].recommended_end == datetime(2026, 12, 30, 13, 0, tzinfo=timezone.utc)
        assert by_id["EXP-A"].estimated_cost_cents == 24_000
        # EXP-B 无缝衔接 13:00-15:00（半开区间首尾相接零冲突，且忽略 PENDING）
        assert by_id["EXP-B"].recommended_start == datetime(2026, 12, 30, 13, 0, tzinfo=timezone.utc)
        assert by_id["EXP-B"].recommended_end == datetime(2026, 12, 30, 15, 0, tzinfo=timezone.utc)
        assert not intervals_overlap(
            by_id["EXP-A"].recommended_start,
            by_id["EXP-A"].recommended_end,
            by_id["EXP-B"].recommended_start,
            by_id["EXP-B"].recommended_end,
        )

    def test_milp_beats_greedy_and_enforces_budget_and_maintenance(self) -> None:
        """经典 MILP 吊打贪心场景：窗口仅 2 小时，1 个 2 小时中等权重任务 vs 2 个 1 小时高总权重任务."""
        equipments = [
            EquipmentSnapshot(
                id=1,
                code="SEM-201",
                name="扫描电镜",
                category="显微成像",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=10_000,
            ),
            EquipmentSnapshot(
                id=2,
                code="SEM-202",
                name="备用扫描电镜",
                category="显微成像",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=20_000,
            ),
        ]
        # 2号设备全窗口维护不可排；1号设备仅 09:00-11:00 共 2 小时可用
        mw = MaintenanceWindow(
            equipment_id=2,
            start_time=datetime(2026, 12, 30, 9, 0, tzinfo=timezone.utc),
            end_time=datetime(2026, 12, 30, 11, 0, tzinfo=timezone.utc),
            reason="光路校准",
        )
        req = MilpScheduleRequest(
            now=NOW,
            window_start=datetime(2026, 12, 30, 9, 0, tzinfo=timezone.utc),
            window_end=datetime(2026, 12, 30, 11, 0, tzinfo=timezone.utc),
            slot_minutes=30,
            equipments=equipments,
            maintenance_windows=[mw],
            requests=[
                # 单个高权重 2h 任务（权重 6.0），单看最高
                BatchExperimentRequest(
                    request_id="BIG-SINGLE",
                    title="单次长时实验",
                    duration_minutes=120,
                    priority_weight=6.0,
                    required_category="显微成像",
                ),
                # 两个 1h 任务合计权重 4.5 + 4.5 = 9.0 > 6.0，全局 MILP 必须选这两个！
                BatchExperimentRequest(
                    request_id="PAIR-1",
                    title="紧急短测 A",
                    duration_minutes=60,
                    priority_weight=4.5,
                    required_category="显微成像",
                    max_budget_cents=12_000,
                ),
                BatchExperimentRequest(
                    request_id="PAIR-2",
                    title="紧急短测 B",
                    duration_minutes=60,
                    priority_weight=4.5,
                    required_category="显微成像",
                    max_budget_cents=12_000,
                ),
                # 预算不足的申请（10000 分/小时，1h 需 10000 分 > 预算 5000 分）
                BatchExperimentRequest(
                    request_id="OVER-BUDGET",
                    title="低预算实验",
                    duration_minutes=60,
                    priority_weight=10.0,
                    required_category="显微成像",
                    max_budget_cents=5_000,
                ),
            ],
        )

        result = solve_milp_schedule(req, actor=ADMIN, now=NOW)
        assert result.solver_status == "OPTIMAL"
        assigned_ids = {a.request_id for a in result.assignments}
        assert assigned_ids == {"PAIR-1", "PAIR-2"}
        assert result.total_priority_score == pytest.approx(9.0)
        assert result.total_estimated_cost_cents == 20_000

        unsched_map = {u.request_id: u.reason for u in result.unscheduled}
        assert "预算" in unsched_map["OVER-BUDGET"]
        assert "BIG-SINGLE" in unsched_map


class TestPredictiveMaintenance:
    """验证 scikit-learn IsolationForest + scipy.stats.weibull_min 异常检出与维护窗推荐."""

    def test_detects_high_risk_anomaly_and_finds_zero_conflict_window(self) -> None:
        healthy_eq = EquipmentSnapshot(
            id=1,
            code="HPLC-105",
            name="高效液相色谱仪",
            category="分析检测",
            status=EquipmentStatus.AVAILABLE,
            hourly_price_cents=0,
        )
        risky_eq = EquipmentSnapshot(
            id=2,
            code="SEM-201",
            name="场发射扫描电子显微镜",
            category="显微成像",
            status=EquipmentStatus.AVAILABLE,
            hourly_price_cents=12_000,
        )

        # 高风险设备在 09:00-11:00 有已支付预约，维护窗必须自动避开它！
        busy_res = ReservationSnapshot(
            id=501,
            equipment_id=2,
            requester_id=5,
            requester_name="林知夏",
            purpose="重点课题测试",
            start_time=datetime(2026, 12, 29, 9, 0, tzinfo=timezone.utc),
            end_time=datetime(2026, 12, 29, 11, 0, tzinfo=timezone.utc),
            status=ReservationStatus.PAID,
        )

        req = PredictiveMaintenanceRequest(
            now=NOW,
            horizon_days=7,
            maintenance_duration_minutes=120,
            equipments=[
                EquipmentTelemetryInput(
                    equipment=healthy_eq,
                    utilization_7d_ratio=0.22,
                    long_session_count_30d=1,
                    fault_work_order_count_90d=0,
                    open_fault_work_orders=0,
                    mtbf_hours=900.0,
                    hours_since_last_maintenance=48.0,
                    abnormal_cancel_refund_count_30d=0,
                    upcoming_reservations=[],
                ),
                EquipmentTelemetryInput(
                    equipment=risky_eq,
                    utilization_7d_ratio=0.92,
                    long_session_count_30d=11,
                    fault_work_order_count_90d=5,
                    open_fault_work_orders=1,
                    mtbf_hours=72.0,
                    hours_since_last_maintenance=380.0,
                    abnormal_cancel_refund_count_30d=4,
                    upcoming_reservations=[busy_res],
                ),
            ],
        )

        result = evaluate_predictive_maintenance(req, actor=TECH, now=NOW)
        assert result.total_evaluated == 2
        assert result.high_risk_count >= 1
        # 排序后第一条必须是高风险异常设备 SEM-201
        top = result.assessments[0]
        assert top.equipment_code == "SEM-201"
        assert top.health_level == EquipmentHealthLevel.HIGH_RISK
        assert top.failure_probability_7d > result.assessments[1].failure_probability_7d
        assert top.anomaly_score > result.assessments[1].anomaly_score
        assert top.recommended_maintenance_window is not None
        assert top.recommended_maintenance_window.is_zero_conflict is True
        assert not intervals_overlap(
            top.recommended_maintenance_window.recommended_start,
            top.recommended_maintenance_window.recommended_end,
            busy_res.start_time,
            busy_res.end_time,
        )

    def test_api_endpoints_and_rbac_enforcement(self) -> None:
        client = TestClient(create_app())

        # 健康检查暴露两大科学计算引擎
        health = client.get("/health")
        assert health.status_code == 200
        engines = health.json()["scientific_engines"]
        assert any("milp" in e.lower() for e in engines)
        assert any("isolationforest" in e.lower() for e in engines)

        # 学生调用预测性维护接口被 Python 侧 @require_roles 拦截返回 403
        pm_payload = {
            "now": NOW.isoformat(),
            "equipments": [
                {
                    "equipment": {
                        "id": 1,
                        "code": "SEM-201",
                        "name": "电镜",
                        "category": "显微成像",
                        "status": "AVAILABLE",
                        "hourly_price_cents": 12000,
                    },
                    "utilization_7d_ratio": 0.3,
                }
            ],
        }
        forbidden = client.post(
            "/v1/ml/predictive-maintenance",
            headers={"X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"], "X-LabFlow-User-Id": "5", "X-LabFlow-Role": "STUDENT"},
            json=pm_payload,
        )
        assert forbidden.status_code == 403
        assert forbidden.json()["code"] == "ROLE_FORBIDDEN"

        # 维修员调用预测性维护成功
        allowed = client.post(
            "/v1/ml/predictive-maintenance",
            headers={"X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"], "X-LabFlow-User-Id": "3", "X-LabFlow-Role": "TECHNICIAN"},
            json=pm_payload,
        )
        assert allowed.status_code == 200
        assert allowed.json()["total_evaluated"] == 1

        # 学生可以调用 MILP 批量排期建议
        milp_payload = {
            "now": NOW.isoformat(),
            "window_start": "2026-12-30T09:00:00Z",
            "window_end": "2026-12-30T13:00:00Z",
            "slot_minutes": 30,
            "equipments": [
                {
                    "id": 2,
                    "code": "HPLC-105",
                    "name": "高效液相色谱仪",
                    "category": "分析检测",
                    "status": "AVAILABLE",
                    "hourly_price_cents": 0,
                }
            ],
            "existing_reservations": [],
            "requests": [
                {
                    "request_id": "R1",
                    "title": "液相分析测试",
                    "duration_minutes": 60,
                    "priority_weight": 2.0,
                }
            ],
        }
        milp_resp = client.post(
            "/v1/solver/milp-schedule",
            headers={"X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"], "X-LabFlow-User-Id": "5", "X-LabFlow-Role": "STUDENT"},
            json=milp_payload,
        )
        assert milp_resp.status_code == 200
        assert milp_resp.json()["solver_status"] == "OPTIMAL"
        assert milp_resp.json()["scheduled_count"] == 1
