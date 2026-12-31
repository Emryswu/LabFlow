"""LangGraph 状态图多分支路由、Human-in-the-Loop 门控与 FastAPI 端到端测试."""

from __future__ import annotations

import json
import os
from datetime import datetime, timedelta, timezone

import httpx
import pytest

from labflow_ai_copilot.app import create_app
from labflow_ai_copilot.backend_adapter import SandboxLabFlowAdapter, LiveLabFlowAdapter
from labflow_ai_copilot.copilot_graph import GRAPH_NODE_NAMES, LabFlowOpsCopilot
from labflow_ai_copilot.schemas import (
    ActorContext,
    CopilotIntent,
    CopilotRunRequest,
    ReconcileAuditRequest,
    SlotRecommendRequest,
    UserRole,
    WorkOrderInput,
)

UTC = timezone.utc
FIXED_NOW = datetime(2026, 12, 29, 8, 0, 0, tzinfo=UTC)


def _headers(role: UserRole, user_id: int = 1, username: str = "demo") -> dict[str, str]:
    return {
        "X-LabFlow-Service-Secret": os.environ["LABFLOW_SIDECAR_SHARED_SECRET"],
        "X-LabFlow-User-Id": str(user_id),
        "X-LabFlow-Role": role.value,
        "X-LabFlow-Username": username,
        "X-LabFlow-Display-Name": f"{role.value.lower()}-tester",
    }


@pytest.mark.asyncio
async def test_langgraph_routes_forbidden_student_reconcile_with_audit() -> None:
    """学生请求 PAYMENT_RECONCILE 时，LangGraph 必须路由至 reject_forbidden 并写入审计."""
    copilot = LabFlowOpsCopilot()
    student = ActorContext(
        user_id=201, username="student", display_name="林同学", role=UserRole.STUDENT
    )
    resp = await copilot.run(
        CopilotRunRequest(
            intent=CopilotIntent.PAYMENT_RECONCILE,
            now=FIXED_NOW,
            reconcile_request=ReconcileAuditRequest(settlement_date="2026-12-28"),
        ),
        actor=student,
    )
    assert resp.route_taken == "reject_forbidden"
    assert resp.forbidden is True
    assert resp.error_code == "ROLE_FORBIDDEN"
    assert resp.confirmation_plan is None
    assert any(a.outcome == "FORBIDDEN" for a in resp.audit_trail)


@pytest.mark.asyncio
async def test_langgraph_admin_triage_issues_human_confirmation_card() -> None:
    """管理员高危报修分诊必须经由 human_confirmation_gate 签发确认卡且不静默执行写操作."""
    copilot = LabFlowOpsCopilot()
    admin = ActorContext(
        user_id=1, username="admin", display_name="系统管理员", role=UserRole.ADMIN
    )
    resp = await copilot.run(
        CopilotRunRequest(
            intent=CopilotIntent.FAULT_TRIAGE,
            now=FIXED_NOW,
            work_order=WorkOrderInput(
                equipment_id=1,
                title="电镜真空失压与高压报警",
                description="分子泵报警且高压电源触发安全联锁，需要紧急停机检修。",
            ),
        ),
        actor=admin,
    )
    assert resp.route_taken == "triage_fault_and_impact"
    assert resp.forbidden is False
    assert resp.payload["severity"] == "CRITICAL"
    assert resp.payload["will_take_equipment_offline"] is True
    assert resp.payload["estimated_total_refund_cents"] == 24_000
    assert len(resp.payload["refunding_reservations_untouched"]) == 1
    assert resp.confirmation_plan is not None
    assert resp.confirmation_plan.requires_confirmation is True
    assert resp.confirmation_plan.action_idempotency_key.startswith("LFOPS:")
    assert any(a.action == "HUMAN_CONFIRMATION_GATE_ISSUED" for a in resp.audit_trail)


@pytest.mark.asyncio
async def test_fastapi_health_and_auth_header_enforcement() -> None:
    """验证 /health 拓扑输出、缺 Header 返回 401，以及 body extra='forbid' 拒绝伪造申请人."""
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        health_resp = await client.get("/health")
        assert health_resp.status_code == 200
        health_body = health_resp.json()
        assert health_body["status"] == "ok"
        assert health_body["langgraph_nodes"] == list(GRAPH_NODE_NAMES)

        # 缺少身份头 -> 401
        unauth = await client.post(
            "/v1/workorders/triage",
            json={"equipment_id": 1, "title": "测试故障", "description": "样品台无法回零"},
        )
        assert unauth.status_code == 401

        # 尝试在 body 中伪造 reporter_id -> Pydantic extra="forbid" 直接 422 拒绝！
        spoofed = await client.post(
            "/v1/workorders/triage",
            headers=_headers(UserRole.STUDENT, user_id=201),
            json={
                "equipment_id": 1,
                "title": "测试故障",
                "description": "样品台无法回零",
                "reporter_id": 1,
            },
        )
        assert spoofed.status_code == 422


async def _reconcile_payload():
    bill, ledger = await SandboxLabFlowAdapter().load_default_reconciliation_sample(
        settlement_date="2026-12-28", now=FIXED_NOW
    )
    return {"settlement_date": "2026-12-28", "now": FIXED_NOW.isoformat(),
            "bill_lines": bill, "ledger": ledger.model_dump(mode="json")}


@pytest.mark.asyncio
async def test_fastapi_endpoints_slot_recommend_and_reconcile_rbac() -> None:
    """验证排期推荐学生脱敏 + 精确计费，以及 T+1 对账端点 RBAC 403/200."""
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    base_day = FIXED_NOW.replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)

    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        # 1) 学生查询 SEM-201 与 #101 (09:00-11:00) 冲突的时段 -> 返回冲突且隐藏他人姓名
        slot_resp = await client.post(
            "/v1/reservations/recommend-slots",
            headers=_headers(UserRole.STUDENT, user_id=999, username="new_student"),
            json={
                "equipment_id": 1,
                "desired_start": (base_day + timedelta(hours=9, minutes=30)).isoformat(),
                "desired_end": (base_day + timedelta(hours=10, minutes=30)).isoformat(),
                "now": FIXED_NOW.isoformat(),
            },
        )
        assert slot_resp.status_code == 200
        slot_data = slot_resp.json()
        assert slot_data["desired_has_conflict"] is True
        assert slot_data["desired_amount_cents"] == 12_000
        assert len(slot_data["conflicts_with"]) == 1
        assert slot_data["conflicts_with"][0]["requester_name"] is None
        assert len(slot_data["recommendations"]) >= 1

        # 2) 学生调用 T+1 流式对账 -> 403 并带审计留痕
        student_reconcile = await client.post(
            "/v1/reconciliation/stream-audit",
            headers=_headers(UserRole.STUDENT, user_id=201),
            json={"settlement_date": "2026-12-28", "now": FIXED_NOW.isoformat()},
        )
        assert student_reconcile.status_code == 403
        assert student_reconcile.json()["code"] == "ROLE_FORBIDDEN"
        assert len(student_reconcile.json()["audit_trail"]) >= 1

        # 3) 管理员调用 T+1 流式对账 -> 200 检出差账、忽略 FAILED、签发确认卡
        admin_reconcile = await client.post(
            "/v1/reconciliation/stream-audit",
            headers=_headers(UserRole.ADMIN, user_id=1),
            json=await _reconcile_payload(),
        )
        assert admin_reconcile.status_code == 200
        rec_data = admin_reconcile.json()
        assert rec_data["discrepancy_count"] == 3
        assert rec_data["ignored_non_success_count"] == 1
        assert rec_data["confirmation_plan"] is not None
        assert rec_data["confirmation_plan"]["requires_confirmation"] is True


@pytest.mark.asyncio
async def test_fastapi_copilot_sse_stream_emits_steps_confirmation_audit_and_done() -> None:
    """验证 /v1/copilot/stream 异步生成器 SSE 推送完整节点事件帧."""
    app = create_app()
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        resp = await client.post(
            "/v1/copilot/stream",
            headers=_headers(UserRole.ADMIN, user_id=1),
            json={
                "intent": "PAYMENT_RECONCILE",
                "now": FIXED_NOW.isoformat(),
                "reconcile_request": await _reconcile_payload(),
            },
        )
        assert resp.status_code == 200
        assert resp.headers["content-type"].startswith("text/event-stream")

        events: list[tuple[str, dict]] = []
        current_event: str | None = None
        for line in resp.text.splitlines():
            if line.startswith("event: "):
                current_event = line[len("event: ") :].strip()
            elif line.startswith("data: ") and current_event is not None:
                events.append((current_event, json.loads(line[len("data: ") :])))
                current_event = None

        event_names = [name for name, _ in events]
        step_nodes = [data["node"] for name, data in events if name == "step"]

        assert "authenticate_and_route" in step_nodes
        assert "diagnose_payment_discrepancy" in step_nodes
        assert "synthesize_ops_brief" in step_nodes
        assert "human_confirmation_gate" in step_nodes
        assert "confirmation_required" in event_names
        assert "audit" in event_names
        assert event_names[-1] == "done"
        done_payload = events[-1][1]
        assert done_payload["route_taken"] == "diagnose_payment_discrepancy"
        assert done_payload["confirmation_plan"]["requires_confirmation"] is True


@pytest.mark.asyncio
async def test_service_auth_rejects_forged_admin_and_unconfigured_secret(monkeypatch) -> None:
    endpoint = "/v1/reconciliation/stream-audit"
    body = await _reconcile_payload()
    forged = _headers(UserRole.ADMIN, user_id=999999)
    forged.pop("X-LabFlow-Service-Secret")
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=create_app()), base_url="http://test") as client:
        for headers in (forged, {**forged, "X-LabFlow-Service-Secret": "incorrect"}):
            response = await client.post(endpoint, headers=headers, json=body)
            assert response.status_code == 401
            assert response.json()["detail"]["code"] == "SERVICE_AUTH_FAILED"
        assert (await client.post(endpoint, headers=_headers(UserRole.ADMIN), json=body)).status_code == 200
    monkeypatch.delenv("LABFLOW_SIDECAR_SHARED_SECRET")
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=create_app()), base_url="http://test") as client:
        response = await client.post(endpoint, headers=forged, json=body)
        assert response.status_code == 503
        assert response.json()["detail"]["code"] == "SERVICE_AUTH_UNCONFIGURED"


@pytest.mark.asyncio
@pytest.mark.parametrize("adapter", [SandboxLabFlowAdapter(), LiveLabFlowAdapter()])
async def test_no_synthetic_reconciliation_on_missing_real_inputs(adapter) -> None:
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=create_app(adapter=adapter)),
        base_url="http://test",
    ) as client:
        for body in (
            {"settlement_date": "2000-01-01"},
            {"settlement_date": "2026-12-28", "bill_lines": []},
            {"settlement_date": "2026-12-28", "ledger": {"orders": [], "transactions": []}},
        ):
            response = await client.post("/v1/reconciliation/stream-audit",
                                         headers=_headers(UserRole.ADMIN), json=body)
            assert response.status_code == 400
            assert response.json()["code"] == "MISSING_RECONCILIATION_INPUTS"
        response = await client.post("/v1/copilot/stream",
                                     headers=_headers(UserRole.ADMIN),
                                     json={"intent": "PAYMENT_RECONCILE", "reconcile_request": {}})
        assert response.status_code == 400
