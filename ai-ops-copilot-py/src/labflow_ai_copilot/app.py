"""FastAPI 智能运维副驾驶微服务入口.

安全与工程特性：
1. 通过 FastAPI `Depends` 从网关/服务端透传 HTTP Header（`X-LabFlow-User-Id`、`X-LabFlow-Role` 等）
   构造 `ActorContext`，严禁在请求体里伪造申请人/操作人身份；
2. 统一拦截 `RoleForbiddenError` -> HTTP 403 并附带审计留痕，拦截 `DomainRuleViolation` -> HTTP 409；
3. `/v1/copilot/stream` 采用真正的 `async def` + `yield` SSE 异步生成器，实时推送 LangGraph
   `step`、`confirmation_required`、`audit` 与 `done` 事件帧。
"""

from __future__ import annotations

import hmac
import json
import os
from collections.abc import AsyncIterator
from typing import Annotated
from urllib.parse import unquote

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse

from labflow_ai_copilot import __version__
from labflow_ai_copilot.backend_adapter import (
    LabFlowDataAdapter,
    LiveLabFlowAdapter,
    SandboxLabFlowAdapter,
)
from labflow_ai_copilot.copilot_graph import GRAPH_NODE_NAMES, LabFlowOpsCopilot, require_reconciliation_inputs
from labflow_ai_copilot.decorators import RoleForbiddenError
from labflow_ai_copilot.domain import (
    DEFAULT_MAX_ACTIVE_PER_USER,
    DEFAULT_PAYMENT_WINDOW,
    DomainRuleViolation,
)
from labflow_ai_copilot.llm_client import OpenAICompatibleOpsLLMClient, OpsLLMClient
from labflow_ai_copilot.milp_scheduler import solve_milp_schedule
from labflow_ai_copilot.predictive_maintenance import evaluate_predictive_maintenance
from labflow_ai_copilot.schemas import (
    ActorContext,
    CopilotIntent,
    CopilotRunRequest,
    MilpScheduleRequest,
    MilpScheduleResult,
    PredictiveMaintenanceRequest,
    PredictiveMaintenanceResult,
    ReconcileAuditRequest,
    ReconcileAuditResult,
    SlotRecommendRequest,
    SlotRecommendResult,
    UserRole,
    WorkOrderInput,
    WorkOrderTriageResult,
)


def _format_sse(event: str, data: dict) -> str:
    payload = json.dumps(data, ensure_ascii=False)
    return f"event: {event}\ndata: {payload}\n\n"


def get_actor_context(
    request: Request,
    x_labflow_service_secret: Annotated[str | None, Header(alias="X-LabFlow-Service-Secret")] = None,
    x_labflow_user_id: Annotated[int | None, Header(alias="X-LabFlow-User-Id")] = None,
    x_labflow_role: Annotated[str | None, Header(alias="X-LabFlow-Role")] = None,
    x_labflow_username: Annotated[str | None, Header(alias="X-LabFlow-Username")] = None,
    x_labflow_display_name: Annotated[
        str | None, Header(alias="X-LabFlow-Display-Name")
    ] = None,
) -> ActorContext:
    """FastAPI 依赖注入：从受信任 Header 提取操作人上下文，绝不从 request body 取身份."""
    expected = request.app.state.shared_secret
    if not expected:
        raise HTTPException(status_code=503, detail={"code": "SERVICE_AUTH_UNCONFIGURED"})
    if x_labflow_service_secret is None or not hmac.compare_digest(
        expected.encode("utf-8"), x_labflow_service_secret.encode("utf-8")
    ):
        raise HTTPException(status_code=401, detail={"code": "SERVICE_AUTH_FAILED"})
    if x_labflow_user_id is None or x_labflow_user_id <= 0:
        raise HTTPException(
            status_code=401,
            detail={
                "code": "AUTH_HEADER_MISSING",
                "message": "缺少有效的服务端透传身份头 X-LabFlow-User-Id",
            },
        )
    if not x_labflow_role:
        raise HTTPException(
            status_code=401,
            detail={
                "code": "AUTH_ROLE_MISSING",
                "message": "缺少有效的服务端透传角色头 X-LabFlow-Role",
            },
        )
    try:
        role = UserRole(x_labflow_role.strip().upper())
    except ValueError as exc:
        raise HTTPException(
            status_code=401,
            detail={
                "code": "INVALID_ROLE_HEADER",
                "message": f"非法的角色标识: {x_labflow_role}",
            },
        ) from exc

    username = (x_labflow_username or f"user_{x_labflow_user_id}").strip()
    display_name = unquote((x_labflow_display_name or username).strip())
    return ActorContext(
        user_id=x_labflow_user_id,
        username=username,
        display_name=display_name,
        role=role,
    )


def get_bearer_token(
    authorization: Annotated[str | None, Header(alias="Authorization")] = None,
) -> str | None:
    if not authorization:
        return None
    prefix = "Bearer "
    if authorization.startswith(prefix):
        return authorization[len(prefix) :].strip() or None
    return None


def _build_default_adapter() -> LabFlowDataAdapter:
    mode = os.getenv("LABFLOW_ADAPTER_MODE", "sandbox").strip().lower()
    if mode == "live":
        base_url = os.getenv("LABFLOW_BACKEND_URL", "http://127.0.0.1:18080")
        return LiveLabFlowAdapter(base_url=base_url)
    return SandboxLabFlowAdapter()


def create_app(
    *,
    adapter: LabFlowDataAdapter | None = None,
    llm_client: OpsLLMClient | None = None,
) -> FastAPI:
    """FastAPI 应用工厂（便于单测注入自定义 Adapter / Mock LLMClient）."""
    copilot = LabFlowOpsCopilot(
        adapter=adapter or _build_default_adapter(),
        llm_client=llm_client or OpenAICompatibleOpsLLMClient.from_env(),
    )

    app = FastAPI(
        title="LabFlow AI Ops Copilot",
        version=__version__,
        description=(
            "面向 LabFlow 高校实验室设备预约与故障工单平台的智能运维与业务诊断副驾驶微服务 "
            "(FastAPI + Pydantic v2 + LangGraph)"
        ),
    )
    app.state.copilot = copilot
    app.state.shared_secret = os.getenv("LABFLOW_SIDECAR_SHARED_SECRET", "").strip()

    @app.exception_handler(RoleForbiddenError)
    async def _handle_role_forbidden(
        _request: Request, exc: RoleForbiddenError
    ) -> JSONResponse:
        return JSONResponse(
            status_code=403,
            content={
                "code": exc.code,
                "message": exc.message,
                "actor_role": exc.actor.role.value,
                "allowed_roles": [r.value for r in exc.allowed_roles],
            },
        )

    @app.exception_handler(DomainRuleViolation)
    async def _handle_domain_violation(
        _request: Request, exc: DomainRuleViolation
    ) -> JSONResponse:
        return JSONResponse(
            status_code=exc.http_status,
            content={"code": exc.code, "message": exc.message},
        )

    @app.get("/health")
    async def health() -> dict:
        return {
            "status": "ok",
            "service": "labflow-ai-ops-copilot",
            "version": __version__,
            "adapter": type(copilot.adapter).__name__,
            "langgraph_nodes": list(GRAPH_NODE_NAMES),
            "scientific_engines": [
                "scipy.optimize.milp (HiGHS)",
                "scikit-learn IsolationForest + scipy.stats.weibull_min",
            ],
            "business_invariants": {
                "max_active_reservations_per_user": DEFAULT_MAX_ACTIVE_PER_USER,
                "payment_window_minutes": int(DEFAULT_PAYMENT_WINDOW.total_seconds() // 60),
                "occupied_statuses": ["APPROVED", "AWAITING_PAYMENT", "PAID"],
                "quota_statuses": [
                    "PENDING",
                    "APPROVED",
                    "AWAITING_PAYMENT",
                    "PAID",
                    "REFUNDING",
                ],
                "billing_rounding": "subsecond_ceil_per_started_minute_to_cent",
                "human_in_the_loop_write_gate": True,
            },
        }

    @app.post("/v1/workorders/triage", response_model=WorkOrderTriageResult)
    async def triage_work_order(
        body: WorkOrderInput,
        actor: Annotated[ActorContext, Depends(get_actor_context)],
        bearer_token: Annotated[str | None, Depends(get_bearer_token)],
    ) -> WorkOrderTriageResult:
        run_resp = await copilot.run(
            CopilotRunRequest(
                intent=CopilotIntent.FAULT_TRIAGE,
                now=body.now,
                work_order=body,
            ),
            actor=actor,
            bearer_token=bearer_token,
        )
        if run_resp.forbidden:
            raise HTTPException(
                status_code=403,
                detail={
                    "code": run_resp.error_code or "ROLE_FORBIDDEN",
                    "message": run_resp.error_message,
                    "audit_trail": [r.model_dump(mode="json") for r in run_resp.audit_trail],
                },
            )
        return WorkOrderTriageResult.model_validate(
            {
                **run_resp.payload,
                "ops_brief": run_resp.ops_brief,
                "confirmation_plan": (
                    run_resp.confirmation_plan.model_dump(mode="json")
                    if run_resp.confirmation_plan
                    else None
                ),
                "audit_trail": [r.model_dump(mode="json") for r in run_resp.audit_trail],
            }
        )

    @app.post("/v1/reservations/recommend-slots", response_model=SlotRecommendResult)
    async def recommend_reservation_slots(
        body: SlotRecommendRequest,
        actor: Annotated[ActorContext, Depends(get_actor_context)],
        bearer_token: Annotated[str | None, Depends(get_bearer_token)],
    ) -> SlotRecommendResult:
        run_resp = await copilot.run(
            CopilotRunRequest(
                intent=CopilotIntent.SLOT_RECOMMEND,
                now=body.now,
                slot_request=body,
            ),
            actor=actor,
            bearer_token=bearer_token,
        )
        return SlotRecommendResult.model_validate(
            {
                **run_resp.payload,
                "ops_brief": run_resp.ops_brief,
                "audit_trail": [r.model_dump(mode="json") for r in run_resp.audit_trail],
            }
        )

    @app.post("/v1/reconciliation/stream-audit", response_model=ReconcileAuditResult)
    async def stream_reconciliation_audit(
        body: ReconcileAuditRequest,
        actor: Annotated[ActorContext, Depends(get_actor_context)],
        bearer_token: Annotated[str | None, Depends(get_bearer_token)],
    ) -> ReconcileAuditResult:
        run_resp = await copilot.run(
            CopilotRunRequest(
                intent=CopilotIntent.PAYMENT_RECONCILE,
                now=body.now,
                reconcile_request=body,
            ),
            actor=actor,
            bearer_token=bearer_token,
        )
        if run_resp.forbidden:
            return JSONResponse(  # type: ignore[return-value]
                status_code=403,
                content={
                    "code": run_resp.error_code or "ROLE_FORBIDDEN",
                    "message": run_resp.error_message,
                    "ops_brief": run_resp.ops_brief,
                    "audit_trail": [r.model_dump(mode="json") for r in run_resp.audit_trail],
                },
            )
        return ReconcileAuditResult.model_validate(
            {
                **run_resp.payload,
                "ops_brief": run_resp.ops_brief,
                "confirmation_plan": (
                    run_resp.confirmation_plan.model_dump(mode="json")
                    if run_resp.confirmation_plan
                    else None
                ),
                "audit_trail": [r.model_dump(mode="json") for r in run_resp.audit_trail],
            }
        )

    @app.post("/v1/solver/milp-schedule", response_model=MilpScheduleResult)
    async def run_milp_schedule(
        body: MilpScheduleRequest,
        actor: Annotated[ActorContext, Depends(get_actor_context)],
    ) -> MilpScheduleResult:
        """基于 SciPy HiGHS 0-1 混合整数线性规划的批量实验室排期全局最优求解器."""
        return solve_milp_schedule(body, actor=actor, now=body.now)

    @app.post(
        "/v1/ml/predictive-maintenance", response_model=PredictiveMaintenanceResult
    )
    async def run_predictive_maintenance(
        body: PredictiveMaintenanceRequest,
        actor: Annotated[ActorContext, Depends(get_actor_context)],
    ) -> PredictiveMaintenanceResult:
        """基于 IsolationForest + Weibull 风险率模型的设备异常检测与预测性维护引擎."""
        return evaluate_predictive_maintenance(body, actor=actor, now=body.now)

    @app.post("/v1/copilot/stream")
    async def stream_copilot(
        body: CopilotRunRequest,
        actor: Annotated[ActorContext, Depends(get_actor_context)],
        bearer_token: Annotated[str | None, Depends(get_bearer_token)],
    ) -> StreamingResponse:
        """基于 `async def` + `yield` 的 SSE 实时步骤流端点."""

        if body.intent == CopilotIntent.PAYMENT_RECONCILE and actor.role == UserRole.ADMIN:
            require_reconciliation_inputs(body.reconcile_request)

        async def event_generator() -> AsyncIterator[str]:
            async for event_name, payload in copilot.stream_updates(
                body, actor=actor, bearer_token=bearer_token
            ):
                yield _format_sse(event_name, payload)

        return StreamingResponse(
            event_generator(),
            media_type="text/event-stream",
            headers={
                "Cache-Control": "no-cache",
                "X-Accel-Buffering": "no",
            },
        )

    return app


app = create_app()
