"""基于真实 LangGraph `StateGraph` 的 LabFlow 智能运维副驾驶状态图.

节点拓扑：
    START
      └─▶ authenticate_and_route
            ├─(越权)──▶ reject_forbidden ──▶ END
            ├─(FAULT_TRIAGE)─────▶ triage_fault_and_impact ────┐
            ├─(SLOT_RECOMMEND)───▶ recommend_conflict_free_slots ├─▶ synthesize_ops_brief ─▶ human_confirmation_gate ─▶ END
            └─(PAYMENT_RECONCILE)▶ diagnose_payment_discrepancy ┘
"""

from __future__ import annotations

import hashlib
from collections.abc import AsyncIterator
from datetime import datetime, timedelta, timezone
from typing import Any, Literal, TypedDict

from langgraph.graph import END, START, StateGraph

from labflow_ai_copilot.backend_adapter import LabFlowDataAdapter, SandboxLabFlowAdapter
from labflow_ai_copilot.decorators import (
    RoleForbiddenError,
    audit_action,
    audit_session,
    emit_audit_record,
    require_roles,
)
from labflow_ai_copilot.domain import (
    DEFAULT_MAX_ACTIVE_PER_USER,
    DomainRuleViolation,
    assess_fault_impact,
    calculate_amount_cents,
    classify_fault_description,
    count_user_quota,
    ensure_utc,
    find_conflicts,
    recommend_free_slots,
)
from labflow_ai_copilot.llm_client import MockOpsLLMClient, OpsLLMClient
from labflow_ai_copilot.reconcile_stream import iter_channel_bill_entries, stream_reconciliation_findings
from labflow_ai_copilot.schemas import (
    ActorContext,
    AuditRecord,
    ConfirmationPlanCard,
    ConfirmationRiskLevel,
    CopilotIntent,
    CopilotRunRequest,
    CopilotRunResponse,
    FaultSeverity,
    ReconcileAuditRequest,
    ReconcileAuditResult,
    ReconcileFindingKind,
    SlotRecommendRequest,
    SlotRecommendResult,
    UserRole,
    WorkOrderInput,
    WorkOrderTriageResult,
)

def require_reconciliation_inputs(req: ReconcileAuditRequest | None) -> None:
    if req is None or req.bill_lines is None or req.ledger is None:
        raise DomainRuleViolation(
            "MISSING_RECONCILIATION_INPUTS",
            "Explicit channel bill lines and ledger are required; demo data is never substituted",
            http_status=400,
        )


RouteName = Literal[
    "reject_forbidden",
    "triage_fault_and_impact",
    "recommend_conflict_free_slots",
    "diagnose_payment_discrepancy",
]

GRAPH_NODE_NAMES: tuple[str, ...] = (
    "authenticate_and_route",
    "reject_forbidden",
    "triage_fault_and_impact",
    "recommend_conflict_free_slots",
    "diagnose_payment_discrepancy",
    "synthesize_ops_brief",
    "human_confirmation_gate",
)


class CopilotGraphState(TypedDict, total=False):
    """LangGraph 状态图的强类型 State 定义."""

    actor: ActorContext
    intent: CopilotIntent
    now: datetime
    bearer_token: str | None
    work_order: WorkOrderInput | None
    slot_request: SlotRecommendRequest | None
    reconcile_request: ReconcileAuditRequest | None

    route: RouteName
    forbidden: bool
    error_code: str | None
    error_message: str | None
    structured_payload: dict[str, Any]
    ops_brief: str
    confirmation_plan: ConfirmationPlanCard | None
    pending_write_intent: dict[str, Any] | None
    audit_events: list[dict[str, Any]]


def _stable_action_key(prefix: str, seed: str) -> str:
    digest = hashlib.sha256(seed.encode("utf-8")).hexdigest()[:12]
    return f"{prefix}:{digest}"


class LabFlowOpsCopilot:
    """LabFlow AI 智能运维副驾驶：封装 LangGraph StateGraph 与三大专业服务入口."""

    def __init__(
        self,
        *,
        adapter: LabFlowDataAdapter | None = None,
        llm_client: OpsLLMClient | None = None,
    ) -> None:
        self.adapter: LabFlowDataAdapter = adapter or SandboxLabFlowAdapter()
        self.llm_client: OpsLLMClient = llm_client or MockOpsLLMClient()
        self.graph = self._compile_graph()

    def _compile_graph(self) -> Any:
        builder: StateGraph[CopilotGraphState] = StateGraph(CopilotGraphState)

        builder.add_node("authenticate_and_route", self._node_authenticate_and_route)
        builder.add_node("reject_forbidden", self._node_reject_forbidden)
        builder.add_node("triage_fault_and_impact", self._node_triage_fault_and_impact)
        builder.add_node(
            "recommend_conflict_free_slots", self._node_recommend_conflict_free_slots
        )
        builder.add_node(
            "diagnose_payment_discrepancy", self._node_diagnose_payment_discrepancy
        )
        builder.add_node("synthesize_ops_brief", self._node_synthesize_ops_brief)
        builder.add_node("human_confirmation_gate", self._node_human_confirmation_gate)

        builder.add_edge(START, "authenticate_and_route")
        builder.add_conditional_edges(
            "authenticate_and_route",
            self._route_selector,
            {
                "reject_forbidden": "reject_forbidden",
                "triage_fault_and_impact": "triage_fault_and_impact",
                "recommend_conflict_free_slots": "recommend_conflict_free_slots",
                "diagnose_payment_discrepancy": "diagnose_payment_discrepancy",
            },
        )
        builder.add_edge("reject_forbidden", END)
        builder.add_edge("triage_fault_and_impact", "synthesize_ops_brief")
        builder.add_edge("recommend_conflict_free_slots", "synthesize_ops_brief")
        builder.add_edge("diagnose_payment_discrepancy", "synthesize_ops_brief")
        builder.add_edge("synthesize_ops_brief", "human_confirmation_gate")
        builder.add_edge("human_confirmation_gate", END)

        return builder.compile()

    @staticmethod
    def _route_selector(state: CopilotGraphState) -> RouteName:
        return state["route"]

    # ---------- 装饰器守护的底层权限校验钩子 ----------

    @require_roles(UserRole.ADMIN, action_name="PAYMENT_RECONCILIATION_AUDIT")
    def _assert_admin_reconcile(
        self, actor: ActorContext, *, now: datetime
    ) -> None:
        return None

    @require_roles(
        UserRole.ADMIN,
        UserRole.TECHNICIAN,
        UserRole.TEACHER,
        UserRole.STUDENT,
        action_name="WORK_ORDER_TRIAGE",
    )
    def _assert_triage_actor(
        self, actor: ActorContext, *, now: datetime
    ) -> None:
        return None

    @require_roles(
        UserRole.ADMIN,
        UserRole.TECHNICIAN,
        UserRole.TEACHER,
        UserRole.STUDENT,
        action_name="RESERVATION_SLOT_RECOMMEND",
    )
    def _assert_slot_actor(
        self, actor: ActorContext, *, now: datetime
    ) -> None:
        return None

    # ---------- LangGraph 节点实现 ----------

    async def _node_authenticate_and_route(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        actor = state["actor"]
        intent = state["intent"]
        now = ensure_utc(state["now"])

        try:
            if intent == CopilotIntent.PAYMENT_RECONCILE:
                self._assert_admin_reconcile(actor, now=now)
                route: RouteName = "diagnose_payment_discrepancy"
            elif intent == CopilotIntent.FAULT_TRIAGE:
                self._assert_triage_actor(actor, now=now)
                route = "triage_fault_and_impact"
            elif intent == CopilotIntent.SLOT_RECOMMEND:
                self._assert_slot_actor(actor, now=now)
                route = "recommend_conflict_free_slots"
            else:
                raise ValueError(f"未知的 Copilot 意图: {intent}")
        except RoleForbiddenError as exc:
            return {
                "route": "reject_forbidden",
                "forbidden": True,
                "error_code": exc.code,
                "error_message": exc.message,
                "audit_events": [
                    *state.get("audit_events", []),
                    AuditRecord(
                        actor_id=actor.user_id,
                        actor_role=actor.role,
                        action=f"ROUTE_DENIED_{intent.value}",
                        target_type="COPILOT_GRAPH",
                        target_id=intent.value,
                        outcome="FORBIDDEN",
                        duration_ms=0.0,
                        detail=exc.message,
                        recorded_at=now,
                    ).model_dump(mode="json"),
                ],
            }

        audit_event = AuditRecord(
            actor_id=actor.user_id,
            actor_role=actor.role,
            action=f"ROUTE_ALLOWED_{intent.value}",
            target_type="COPILOT_GRAPH",
            target_id=route,
            outcome="SUCCESS",
            duration_ms=0.0,
            detail=f"角色 {actor.role.value} 通过鉴权，路由至 {route}",
            recorded_at=now,
        )
        emit_audit_record(audit_event)
        return {
            "route": route,
            "forbidden": False,
            "error_code": None,
            "error_message": None,
            "audit_events": [
                *state.get("audit_events", []),
                audit_event.model_dump(mode="json"),
            ],
        }

    async def _node_reject_forbidden(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        msg = state.get("error_message") or "当前角色无权执行该运维操作"
        return {
            "forbidden": True,
            "ops_brief": f"【权限拦截】{msg}。该越权尝试已写入 LabFlow 操作审计日志。",
            "confirmation_plan": None,
            "structured_payload": {
                "code": state.get("error_code", "ROLE_FORBIDDEN"),
                "message": msg,
            },
        }

    @audit_action("COPILOT_FAULT_TRIAGE", target_type="WORK_ORDER")
    async def _node_triage_fault_and_impact(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        actor = state["actor"]
        now = ensure_utc(state["now"])
        req = state.get("work_order")
        if req is None:
            raise ValueError("FAULT_TRIAGE 意图必须提供 work_order 参数")

        degraded_warnings: list[str] = []
        if req.equipment_snapshot is not None and req.reservations_override is not None:
            equipment = req.equipment_snapshot
            reservations = req.reservations_override
            payment_orders = req.payment_orders_override or []
        else:
            bundle = await self.adapter.fetch_equipment_schedule(
                req.equipment_id,
                now=now,
                window_start=now,
                window_end=now + timedelta(days=30),
                bearer_token=state.get("bearer_token"),
            )
            equipment = req.equipment_snapshot or bundle.equipment
            reservations = (
                req.reservations_override
                if req.reservations_override is not None
                else bundle.reservations
            )
            payment_orders = (
                req.payment_orders_override
                if req.payment_orders_override is not None
                else bundle.payment_orders
            )
            degraded_warnings.extend(bundle.degraded_warnings)

        severity, priority, components, checklist = classify_fault_description(
            req.title, req.description
        )
        (
            will_take_offline,
            occupied_to_cancel,
            pending_affected,
            refunding_untouched,
            total_refund_cents,
        ) = assess_fault_impact(
            equipment=equipment,
            reservations=reservations,
            payment_orders=payment_orders,
            actor=actor,
            now=now,
        )

        result_payload = WorkOrderTriageResult(
            equipment=equipment,
            severity=severity,
            suggested_priority=priority,
            suspected_components=components,
            safety_checklist=checklist,
            will_take_equipment_offline=will_take_offline,
            occupied_reservations_to_cancel=occupied_to_cancel,
            pending_reservations_affected=pending_affected,
            refunding_reservations_untouched=refunding_untouched,
            estimated_total_refund_cents=total_refund_cents,
            degraded_warnings=degraded_warnings,
        ).model_dump(mode="json")

        pending_write: dict[str, Any] | None = None
        if will_take_offline:
            affected = [
                f"预约 #{item.reservation_id}（{item.status.value}，预计退款 {item.estimated_refund_cents} 分）"
                for item in occupied_to_cancel
                if item.will_be_cancelled
            ]
            if pending_affected:
                affected.extend(
                    f"待审批预约 #{item.reservation_id}（PENDING，一并关闭）"
                    for item in pending_affected
                    if item.will_be_cancelled
                )
            pending_write = {
                "operation": "MARK_EQUIPMENT_MAINTENANCE_AND_CANCEL_CONFLICTS",
                "target_type": "EQUIPMENT",
                "target_id": str(equipment.id),
                "risk_level": (
                    ConfirmationRiskLevel.CRITICAL
                    if (severity == FaultSeverity.CRITICAL or total_refund_cents > 0)
                    else ConfirmationRiskLevel.HIGH
                ),
                "seed": f"fault|{equipment.id}|{req.title}|{len(occupied_to_cancel)}|{total_refund_cents}",
                "impact_summary": (
                    f"拟将设备 {equipment.code} 置为 MAINTENANCE，联动取消占时段预约 "
                    f"{sum(1 for i in occupied_to_cancel if i.will_be_cancelled)} 条、"
                    f"触发原路全额退款合计 {total_refund_cents} 分（REFUNDING 预约 {len(refunding_untouched)} 条保持不动）。"
                ),
                "affected_items": affected or [f"设备 {equipment.code} 状态置为 MAINTENANCE（无受影响预约）"],
                "confirmation_prompt": (
                    f"是否确认下线设备 {equipment.code} 并按 Equipment→Reservation→PaymentOrder 锁顺序执行联动取消与退款？"
                ),
            }

        return {
            "structured_payload": result_payload,
            "pending_write_intent": pending_write,
        }

    @audit_action("COPILOT_SLOT_RECOMMEND", target_type="RESERVATION")
    async def _node_recommend_conflict_free_slots(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        actor = state["actor"]
        now = ensure_utc(state["now"])
        req = state.get("slot_request")
        if req is None:
            raise ValueError("SLOT_RECOMMEND 意图必须提供 slot_request 参数")

        desired_start = ensure_utc(req.desired_start)
        desired_end = ensure_utc(req.desired_end)
        duration = desired_end - desired_start
        window_start = ensure_utc(req.window_start) if req.window_start else desired_start.replace(
            hour=8, minute=0, second=0, microsecond=0
        )
        window_end = ensure_utc(req.window_end) if req.window_end else (
            desired_start + timedelta(days=2)
        )

        degraded_warnings: list[str] = []
        if req.equipment_snapshot is not None and req.reservations_override is not None:
            equipment = req.equipment_snapshot
            reservations = req.reservations_override
        else:
            bundle = await self.adapter.fetch_equipment_schedule(
                req.equipment_id,
                now=now,
                window_start=window_start,
                window_end=window_end,
                bearer_token=state.get("bearer_token"),
            )
            equipment = req.equipment_snapshot or bundle.equipment
            reservations = (
                req.reservations_override
                if req.reservations_override is not None
                else bundle.reservations
            )
            degraded_warnings.extend(bundle.degraded_warnings)

        conflicts = find_conflicts(desired_start, desired_end, reservations, viewer=actor)
        desired_amount_cents = calculate_amount_cents(
            desired_start, desired_end, equipment.hourly_price_cents
        )
        recommendations = recommend_free_slots(
            equipment=equipment,
            reservations=reservations,
            window_start=window_start,
            window_end=window_end,
            duration=duration,
            now=now,
            viewer=actor,
            max_slots=req.max_suggestions,
            step_minutes=req.step_minutes,
        )
        quota_used = count_user_quota(reservations, actor.user_id)

        result_payload = SlotRecommendResult(
            equipment=equipment,
            desired_start=desired_start,
            desired_end=desired_end,
            desired_amount_cents=desired_amount_cents,
            desired_has_conflict=len(conflicts) > 0,
            conflicts_with=conflicts,
            user_active_quota_used=quota_used,
            user_quota_limit=DEFAULT_MAX_ACTIVE_PER_USER,
            recommendations=recommendations,
            degraded_warnings=degraded_warnings,
        ).model_dump(mode="json")

        return {
            "structured_payload": result_payload,
            "pending_write_intent": None,
        }

    @audit_action("COPILOT_PAYMENT_RECONCILE", target_type="RECONCILIATION")
    async def _node_diagnose_payment_discrepancy(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        now = ensure_utc(state["now"])
        req = state.get("reconcile_request")
        require_reconciliation_inputs(req)
        assert req is not None and req.bill_lines is not None and req.ledger is not None
        bill_lines = req.bill_lines
        ledger = req.ledger
        effective_lines = [
            entry
            for entry in iter_channel_bill_entries(bill_lines)
            if ensure_utc(entry.occurred_at).date().isoformat() == req.settlement_date
        ]

        findings = list(
            stream_reconciliation_findings(
                bill_lines,
                ledger,
                settlement_date=req.settlement_date,
                now=now,
            )
        )
        discrepancies = [f for f in findings if f.is_discrepancy]
        ignored_non_success = [
            f for f in findings if f.kind == ReconcileFindingKind.NON_SUCCESS_IGNORED_OK
        ]
        stuck_refunds = [
            f
            for f in discrepancies
            if f.kind == ReconcileFindingKind.STUCK_REFUNDING_OUTBOUND_EXHAUSTED
        ]

        result_payload = ReconcileAuditResult(
            settlement_date=req.settlement_date,
            total_bill_lines_processed=len(effective_lines),
            discrepancy_count=len(discrepancies),
            ignored_non_success_count=len(ignored_non_success),
            findings=findings,
        ).model_dump(mode="json")

        pending_write: dict[str, Any] | None = None
        if discrepancies:
            affected = [
                f"{f.order_no} [{f.kind.value}] key={f.discrepancy_key} 差额={f.delta_cents}分"
                + ("（关闭差账工单后将释放 REFUNDING 配额）" if f.affects_user_quota else "")
                for f in discrepancies
            ]
            pending_write = {
                "operation": (
                    "CLOSE_OUTBOUND_DISCREPANCY_AND_RELEASE_REFUNDING_QUOTA"
                    if stuck_refunds
                    else "RAISE_PAYMENT_DISCREPANCY_TICKETS"
                ),
                "target_type": "RECONCILIATION",
                "target_id": req.settlement_date,
                "risk_level": (
                    ConfirmationRiskLevel.CRITICAL
                    if stuck_refunds
                    else ConfirmationRiskLevel.HIGH
                ),
                "seed": f"reconcile|{req.settlement_date}|"
                + ",".join(sorted(f.discrepancy_key or f.order_no for f in discrepancies)),
                "impact_summary": (
                    f"账期 {req.settlement_date} 共检出 {len(discrepancies)} 项资金差账/出站卡单"
                    f"（含 {len(stuck_refunds)} 项 REFUNDING 配额卡单）。"
                    "所有差账工单均保持 equipment_taken_offline=False，绝不影响正常设备使用。"
                ),
                "affected_items": affected,
                "confirmation_prompt": (
                    f"请管理员核对渠道实收/实退流水后确认：是否按上述 discrepancy_key 幂等创建/核销差账工单？"
                ),
            }

        return {
            "structured_payload": result_payload,
            "pending_write_intent": pending_write,
        }

    async def _node_synthesize_ops_brief(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        brief = await self.llm_client.synthesize_brief(
            intent=state["intent"].value,
            actor_role=state["actor"].role.value,
            structured_facts=state.get("structured_payload", {}),
        )
        return {"ops_brief": brief}

    async def _node_human_confirmation_gate(
        self, state: CopilotGraphState
    ) -> CopilotGraphState:
        """Human-in-the-Loop 高危写操作门控节点：只签发确认卡，绝不静默执行写接口."""
        write_intent = state.get("pending_write_intent")
        if not write_intent:
            return {"confirmation_plan": None}

        card = ConfirmationPlanCard(
            action_idempotency_key=_stable_action_key(
                "LFOPS", str(write_intent["seed"])
            ),
            operation=str(write_intent["operation"]),
            target_type=str(write_intent["target_type"]),
            target_id=str(write_intent["target_id"]),
            risk_level=write_intent["risk_level"],
            requires_confirmation=True,
            impact_summary=str(write_intent["impact_summary"]),
            affected_items=list(write_intent["affected_items"]),
            confirmation_prompt=str(write_intent["confirmation_prompt"]),
        )
        actor = state["actor"]
        now = ensure_utc(state["now"])
        gate_audit = AuditRecord(
            actor_id=actor.user_id,
            actor_role=actor.role,
            action="HUMAN_CONFIRMATION_GATE_ISSUED",
            target_type=card.target_type,
            target_id=card.target_id,
            outcome="AWAITING_CONFIRMATION",
            duration_ms=0.0,
            detail=f"高危写操作 {card.operation} 已拦截并生成确认卡 {card.action_idempotency_key}",
            recorded_at=now,
        )
        emit_audit_record(gate_audit)
        return {
            "confirmation_plan": card,
            "audit_events": [
                *state.get("audit_events", []),
                gate_audit.model_dump(mode="json"),
            ],
        }

    # ---------- 统一外部调用方法 ----------

    def _build_initial_state(
        self,
        request: CopilotRunRequest,
        actor: ActorContext,
        *,
        bearer_token: str | None = None,
    ) -> CopilotGraphState:
        resolved_now = ensure_utc(
            request.now
            or (request.work_order.now if request.work_order else None)
            or (request.slot_request.now if request.slot_request else None)
            or (request.reconcile_request.now if request.reconcile_request else None)
            or datetime.now(timezone.utc)
        )
        return {
            "actor": actor,
            "intent": request.intent,
            "now": resolved_now,
            "bearer_token": bearer_token,
            "work_order": request.work_order,
            "slot_request": request.slot_request,
            "reconcile_request": request.reconcile_request,
            "audit_events": [],
        }

    async def run(
        self,
        request: CopilotRunRequest,
        actor: ActorContext,
        *,
        bearer_token: str | None = None,
    ) -> CopilotRunResponse:
        initial_state = self._build_initial_state(
            request, actor, bearer_token=bearer_token
        )
        with audit_session() as records:
            final_state: CopilotGraphState = await self.graph.ainvoke(initial_state)
            merged_audits = self._merge_audits(records, final_state.get("audit_events", []))

        return CopilotRunResponse(
            intent=request.intent,
            route_taken=str(final_state.get("route", "unknown")),
            forbidden=bool(final_state.get("forbidden", False)),
            error_code=final_state.get("error_code"),
            error_message=final_state.get("error_message"),
            payload=final_state.get("structured_payload", {}),
            ops_brief=str(final_state.get("ops_brief", "")),
            confirmation_plan=final_state.get("confirmation_plan"),
            audit_trail=merged_audits,
        )

    async def stream_updates(
        self,
        request: CopilotRunRequest,
        actor: ActorContext,
        *,
        bearer_token: str | None = None,
    ) -> AsyncIterator[tuple[str, dict[str, Any]]]:
        """异步生成器（`async def` + `yield`）：逐节点流式产出 LangGraph updates 与最终结果."""
        initial_state = self._build_initial_state(
            request, actor, bearer_token=bearer_token
        )
        final_payload: dict[str, Any] = {}
        final_brief = ""
        final_confirmation: ConfirmationPlanCard | None = None
        final_route = "unknown"
        is_forbidden = False
        error_code: str | None = None
        error_message: str | None = None

        with audit_session() as records:
            async for chunk in self.graph.astream(initial_state, stream_mode="updates"):
                for node_name, node_update in chunk.items():
                    if not isinstance(node_update, dict):
                        continue
                    if "route" in node_update:
                        final_route = str(node_update["route"])
                    if "forbidden" in node_update:
                        is_forbidden = bool(node_update["forbidden"])
                    if "error_code" in node_update:
                        error_code = node_update["error_code"]
                    if "error_message" in node_update:
                        error_message = node_update["error_message"]
                    if "structured_payload" in node_update:
                        final_payload = node_update["structured_payload"]
                    if "ops_brief" in node_update:
                        final_brief = str(node_update["ops_brief"])
                    if "confirmation_plan" in node_update:
                        final_confirmation = node_update["confirmation_plan"]

                    step_data: dict[str, Any] = {
                        "node": node_name,
                        "route": final_route,
                        "forbidden": is_forbidden,
                        "has_payload": "structured_payload" in node_update,
                        "has_brief": "ops_brief" in node_update,
                    }
                    yield "step", step_data

                    if node_name == "human_confirmation_gate" and final_confirmation is not None:
                        yield (
                            "confirmation_required",
                            final_confirmation.model_dump(mode="json"),
                        )

            for rec in records:
                yield "audit", rec.model_dump(mode="json")

            done_resp = CopilotRunResponse(
                intent=request.intent,
                route_taken=final_route,
                forbidden=is_forbidden,
                error_code=error_code,
                error_message=error_message,
                payload=final_payload,
                ops_brief=final_brief,
                confirmation_plan=final_confirmation,
                audit_trail=list(records),
            )
            yield "done", done_resp.model_dump(mode="json")

    @staticmethod
    def _merge_audits(
        collector_records: list[AuditRecord], state_audit_dicts: list[dict[str, Any]]
    ) -> list[AuditRecord]:
        if collector_records:
            return list(collector_records)
        return [AuditRecord.model_validate(item) for item in state_audit_dicts]
