"""自定义装饰器 (@require_roles/@audit_action/@retry_with_jitter) 与异步适配器 settle 降级测试."""

from __future__ import annotations

from datetime import datetime, timezone

import httpx
import pytest

from labflow_ai_copilot.backend_adapter import LiveLabFlowAdapter
from labflow_ai_copilot.decorators import (
    RoleForbiddenError,
    audit_action,
    audit_session,
    require_roles,
    retry_with_jitter,
)
from labflow_ai_copilot.schemas import ActorContext, UserRole

UTC = timezone.utc


def _actor(role: UserRole, user_id: int = 1) -> ActorContext:
    return ActorContext(
        user_id=user_id,
        username=role.value.lower(),
        display_name=role.value,
        role=role,
    )


def test_require_roles_and_audit_action_sync() -> None:
    """同步函数：合法角色放行并记审计，越权角色抛 RoleForbiddenError 并记拒绝审计."""
    fixed_now = datetime(2026, 12, 29, 9, 0, 0, tzinfo=UTC)

    @audit_action("CLOSE_DISCREPANCY", target_type="WORK_ORDER", target_id_arg="order_no")
    @require_roles(UserRole.ADMIN, action_name="CLOSE_DISCREPANCY")
    def close_ticket(actor: ActorContext, order_no: str, *, now: datetime) -> str:
        return f"closed:{order_no}"

    with audit_session() as records:
        res = close_ticket(_actor(UserRole.ADMIN, 1), "LF00000104", now=fixed_now)
        assert res == "closed:LF00000104"
        assert len(records) == 1
        assert records[0].action == "CLOSE_DISCREPANCY"
        assert records[0].target_id == "LF00000104"
        assert records[0].outcome == "SUCCESS"
        assert records[0].recorded_at == fixed_now

    with audit_session() as records:
        with pytest.raises(RoleForbiddenError) as exc_info:
            close_ticket(_actor(UserRole.STUDENT, 201), "LF00000104", now=fixed_now)
        assert exc_info.value.code == "ROLE_FORBIDDEN"
        assert any(r.outcome == "FORBIDDEN" and r.actor_id == 201 for r in records)


@pytest.mark.asyncio
async def test_require_roles_and_retry_with_jitter_async() -> None:
    """异步函数：校验 @require_roles 与 @retry_with_jitter 指数退避重试."""
    attempts = 0

    @require_roles(UserRole.TECHNICIAN, UserRole.ADMIN, action_name="SYNC_EQUIPMENT")
    @retry_with_jitter(max_attempts=3, base_delay_ms=1.0, retry_on=(RuntimeError,))
    async def flaky_sync(actor: ActorContext) -> str:
        nonlocal attempts
        attempts += 1
        if attempts < 3:
            raise RuntimeError("transient redis contention")
        return "synced"

    result = await flaky_sync(_actor(UserRole.TECHNICIAN, 3))
    assert result == "synced"
    assert attempts == 3

    with pytest.raises(RoleForbiddenError):
        await flaky_sync(_actor(UserRole.STUDENT, 201))


@pytest.mark.asyncio
async def test_live_adapter_settle_graceful_degradation_when_directory_fails() -> None:
    """复刻 LabFlow 前端 settle 容错：主预约查询成功、设备名录查询 503 失败时优雅回退到 #equipmentId."""
    now = datetime(2026, 12, 29, 8, 0, 0, tzinfo=UTC)

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/equipment":
            return httpx.Response(503, json={"code": "DIRECTORY_DOWN"})
        if request.url.path == "/api/reservations":
            return httpx.Response(
                200,
                json={
                    "content": [
                        {
                            "id": 501,
                            "equipmentId": 7,
                            "requesterId": 201,
                            "requesterName": "林同学",
                            "purpose": "FTIR 测试",
                            "startTime": "2026-12-30T09:00:00Z",
                            "endTime": "2026-12-30T11:00:00Z",
                            "status": "APPROVED",
                        }
                    ]
                },
            )
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    async with httpx.AsyncClient(transport=transport, base_url="http://127.0.0.1:18080") as client:
        adapter = LiveLabFlowAdapter(client=client)
        bundle = await adapter.fetch_equipment_schedule(equipment_id=7, now=now)

    # 核心预约数据毫发无损，设备名录降级为 #7 并带可读警告
    assert len(bundle.reservations) == 1
    assert bundle.reservations[0].id == 501
    assert bundle.equipment.id == 7
    assert bundle.equipment.code == "#7"
    assert bundle.equipment.is_degraded_fallback is True
    assert len(bundle.degraded_warnings) == 1
    assert "#7" in bundle.degraded_warnings[0]
