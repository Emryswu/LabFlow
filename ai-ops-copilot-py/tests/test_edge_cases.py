"""边角语义与安全护栏回归测试（补足 22+ 全场景覆盖）."""

from __future__ import annotations

import os

import json
from datetime import datetime, timedelta, timezone

import httpx
import pytest

from labflow_ai_copilot.app import create_app
from labflow_ai_copilot.backend_adapter import LiveLabFlowAdapter
from labflow_ai_copilot.decorators import retry_with_jitter
from labflow_ai_copilot.domain import (
    DomainRuleViolation,
    PaymentIdempotency,
    calculate_amount_cents,
    recommend_free_slots,
)
from labflow_ai_copilot.reconcile_stream import stream_reconciliation_findings
from labflow_ai_copilot.schemas import (
    ActorContext,
    EquipmentSnapshot,
    EquipmentStatus,
    LedgerRecord,
    PaymentOrderSnapshot,
    PaymentOrderStatus,
    PaymentRequestSnapshot,
    PaymentRequestStatus,
    PaymentTransactionType,
    ReconcileFindingKind,
    ReservationSnapshot,
    ReservationStatus,
    UserRole,
)

UTC = timezone.utc
FIXED_NOW = datetime(2026, 12, 29, 8, 0, 0, tzinfo=UTC)


def test_obsolete_outbound_refund_still_flags_stuck_refunding_quota() -> None:
    """出站取消退款因金额变动被置 OBSOLETE 时，同样必须检出 REFUNDING 配额卡单."""
    ledger = LedgerRecord(
        orders=[
            PaymentOrderSnapshot(
                order_no="LF00000088", reservation_id=88, equipment_id=1, payer_id=201,
                amount_cents=6_000, paid_cents=6_000, refunded_cents=2_000,
                status=PaymentOrderStatus.PARTIALLY_REFUNDED,
            )
        ],
        outbound_requests=[
            PaymentRequestSnapshot(
                idempotency_key=PaymentIdempotency.cancellation_refund("LF00000088"),
                order_no="LF00000088",
                type=PaymentTransactionType.REFUND,
                amount_cents=6_000,
                status=PaymentRequestStatus.OBSOLETE,
                attempts=1,
                last_error="线下已人工退 2000 分，陈旧 6000 分退款意图作废",
            )
        ],
        reservations=[
            ReservationSnapshot(
                id=88, equipment_id=1, requester_id=201, requester_name="林同学",
                start_time=FIXED_NOW + timedelta(days=1),
                end_time=FIXED_NOW + timedelta(days=1, hours=2),
                status=ReservationStatus.REFUNDING,
            )
        ],
    )
    findings = list(
        stream_reconciliation_findings(
            [], ledger, settlement_date="2026-12-28", now=FIXED_NOW
        )
    )
    assert len(findings) == 1
    assert findings[0].kind == ReconcileFindingKind.STUCK_REFUNDING_OUTBOUND_EXHAUSTED
    assert findings[0].affects_user_quota is True
    assert findings[0].equipment_taken_offline is False


def test_maintenance_or_retired_equipment_returns_no_slot_recommendations() -> None:
    """维护中或已退役设备绝不推荐任何可用预约槽位."""
    day = FIXED_NOW + timedelta(days=1)
    viewer = ActorContext(user_id=201, username="stu", display_name="学生", role=UserRole.STUDENT)
    for status in (EquipmentStatus.MAINTENANCE, EquipmentStatus.RETIRED):
        eq = EquipmentSnapshot(id=3, code="XRD-302", name="衍射仪", status=status, hourly_price_cents=8_000)
        assert (
            recommend_free_slots(
                equipment=eq,
                reservations=[],
                window_start=day,
                window_end=day + timedelta(hours=8),
                duration=timedelta(hours=1),
                now=FIXED_NOW,
                viewer=viewer,
            )
            == []
        )


def test_duration_exceeding_12_hours_raises_domain_violation() -> None:
    """对齐 LabFlow 规则：单次预约最长 12 小时."""
    day = FIXED_NOW + timedelta(days=1)
    eq = EquipmentSnapshot(id=2, code="HPLC-105", name="液相色谱仪", hourly_price_cents=0)
    viewer = ActorContext(user_id=201, username="stu", display_name="学生", role=UserRole.STUDENT)
    with pytest.raises(DomainRuleViolation) as exc_info:
        recommend_free_slots(
            equipment=eq,
            reservations=[],
            window_start=day,
            window_end=day + timedelta(hours=20),
            duration=timedelta(hours=13),
            now=FIXED_NOW,
            viewer=viewer,
        )
    assert exc_info.value.code == "INVALID_RESERVATION_DURATION"


def test_billing_rejects_negative_price_or_non_positive_duration() -> None:
    """防御性参数校验：负单价或结束不晚于开始必须抛出 DomainRuleViolation."""
    with pytest.raises(DomainRuleViolation):
        calculate_amount_cents(FIXED_NOW, FIXED_NOW + timedelta(minutes=10), -1)
    with pytest.raises(DomainRuleViolation):
        calculate_amount_cents(FIXED_NOW, FIXED_NOW, 12_000)


def test_retry_with_jitter_sync_raises_after_exhausting_attempts() -> None:
    """同步重试耗尽最大次数后必须如实抛出最后一次异常."""
    calls = 0

    @retry_with_jitter(max_attempts=2, base_delay_ms=1.0, retry_on=(ConnectionError,))
    def always_down() -> None:
        nonlocal calls
        calls += 1
        raise ConnectionError("backend unavailable")

    with pytest.raises(ConnectionError):
        always_down()
    assert calls == 2


@pytest.mark.asyncio
async def test_live_adapter_happy_path_hydrates_equipment_and_reservations() -> None:
    """直连适配器正常响应时，能完整映射 Java EquipmentResponse 与 ReservationResponse."""
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/equipment":
            return httpx.Response(
                200,
                json={
                    "content": [
                        {
                            "id": 1,
                            "code": "SEM-201",
                            "name": "场发射扫描电子显微镜",
                            "category": "显微成像",
                            "location": "材料楼 A208",
                            "status": "AVAILABLE",
                            "hourlyPriceCents": 12000,
                        }
                    ]
                },
            )
        if request.url.path == "/api/reservations":
            return httpx.Response(200, json={"content": []})
        return httpx.Response(404)

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(handler), base_url="http://127.0.0.1:18080"
    ) as client:
        bundle = await LiveLabFlowAdapter(client=client).fetch_equipment_schedule(
            equipment_id=1, now=FIXED_NOW
        )
    assert bundle.equipment.code == "SEM-201"
    assert bundle.equipment.hourly_price_cents == 12_000
    assert bundle.equipment.is_degraded_fallback is False
    assert bundle.degraded_warnings == []


@pytest.mark.asyncio
async def test_student_fault_triage_does_not_issue_offline_confirmation_card() -> None:
    """学生报修无权将设备置为维护，因此不应签发设备下线的高危确认卡."""
    app = create_app()
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        resp = await client.post(
            "/v1/workorders/triage",
            headers={
                "X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"], "X-LabFlow-User-Id": "201",
                "X-LabFlow-Role": "STUDENT",
                "X-LabFlow-Username": "student",
            },
            json={
                "equipment_id": 1,
                "title": "样品台回零卡顿",
                "description": "自检时限位报错，已尝试重启仍卡在回零位置。",
                "now": FIXED_NOW.isoformat(),
            },
        )
    assert resp.status_code == 200
    data = resp.json()
    assert data["will_take_equipment_offline"] is False
    assert data["confirmation_plan"] is None
    assert data["severity"] == "HIGH"


@pytest.mark.asyncio
async def test_sse_stream_handles_forbidden_route_gracefully() -> None:
    """非管理员访问 /v1/copilot/stream 执行对账时，SSE 流清晰推送 reject_forbidden 与审计事件."""
    app = create_app()
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        resp = await client.post(
            "/v1/copilot/stream",
            headers={
                "X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"], "X-LabFlow-User-Id": "301",
                "X-LabFlow-Role": "TEACHER",
                "X-LabFlow-Username": "teacher",
            },
            json={
                "intent": "PAYMENT_RECONCILE",
                "now": FIXED_NOW.isoformat(),
                "reconcile_request": {"settlement_date": "2026-12-28"},
            },
        )
    assert resp.status_code == 200
    events = []
    cur = None
    for line in resp.text.splitlines():
        if line.startswith("event: "):
            cur = line[7:].strip()
        elif line.startswith("data: ") and cur:
            events.append((cur, json.loads(line[6:])))
            cur = None
    step_nodes = [d["node"] for name, d in events if name == "step"]
    assert "reject_forbidden" in step_nodes
    assert events[-1][0] == "done"
    assert events[-1][1]["forbidden"] is True
    assert events[-1][1]["error_code"] == "ROLE_FORBIDDEN"


@pytest.mark.asyncio
async def test_free_equipment_slot_recommendation_returns_zero_cents() -> None:
    """免费设备（HPLC-105）排期推荐计费 0 分，且标注审批后直接进入 APPROVED."""
    app = create_app()
    day = FIXED_NOW.replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        resp = await client.post(
            "/v1/reservations/recommend-slots",
            headers={
                "X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"], "X-LabFlow-User-Id": "888",
                "X-LabFlow-Role": "TEACHER",
                "X-LabFlow-Username": "teacher",
            },
            json={
                "equipment_id": 2,
                "desired_start": (day + timedelta(hours=10)).isoformat(),
                "desired_end": (day + timedelta(hours=12)).isoformat(),
                "now": FIXED_NOW.isoformat(),
            },
        )
    assert resp.status_code == 200
    data = resp.json()
    assert data["desired_amount_cents"] == 0
    assert data["desired_has_conflict"] is True
    # 教师视角可以看到冲突预约占用人真实姓名
    assert data["conflicts_with"][0]["requester_name"] == "林同学"
    assert data["recommendations"][0]["is_free"] is True
    assert data["recommendations"][0]["estimated_amount_cents"] == 0
    assert "APPROVED" in data["recommendations"][0]["payment_window_note"]
