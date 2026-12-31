"""异步 LLM 客户端抽象：默认零 Key 可跑的确定性 MockOpsLLMClient + 可选真实 OpenAI 兼容接口."""

from __future__ import annotations

import os
from typing import Any, Protocol

import httpx


class OpsLLMClient(Protocol):
    """运维简报汇总 LLM 客户端协议."""

    async def synthesize_brief(
        self, *, intent: str, actor_role: str, structured_facts: dict[str, Any]
    ) -> str: ...


class MockOpsLLMClient:
    """确定性、零外部 Key 依赖的本地运维副驾驶简报生成器（开箱即用 & 单测友好）."""

    async def synthesize_brief(
        self, *, intent: str, actor_role: str, structured_facts: dict[str, Any]
    ) -> str:
        if intent == "FAULT_TRIAGE":
            eq = structured_facts.get("equipment", {})
            severity = structured_facts.get("severity", "NORMAL")
            occupied_cnt = len(structured_facts.get("occupied_reservations_to_cancel", []))
            refund_cents = int(structured_facts.get("estimated_total_refund_cents", 0))
            refunding_cnt = len(structured_facts.get("refunding_reservations_untouched", []))
            offline = structured_facts.get("will_take_equipment_offline", False)
            return (
                f"【故障分诊简报】设备 {eq.get('code', '#?')}（{eq.get('name', '未知')}）判定为 {severity} 级故障；"
                f"当前角色 {actor_role} {'具备设备下线权限' if offline else '仅可取消本人开放预约'}。"
                f"预计影响占时段预约 {occupied_cnt} 条，原路全额退款合计 {refund_cents} 分"
                f"（另有 {refunding_cnt} 条 REFUNDING 预约已在退款中且不占时段，不重复触发退款）。"
            )

        if intent == "SLOT_RECOMMEND":
            eq = structured_facts.get("equipment", {})
            has_conflict = structured_facts.get("desired_has_conflict", False)
            recs = structured_facts.get("recommendations", [])
            desired_cents = int(structured_facts.get("desired_amount_cents", 0))
            conflict_desc = (
                f"期望时段存在 {len(structured_facts.get('conflicts_with', []))} 条占时段冲突"
                if has_conflict
                else "期望时段当前无占时段冲突，可直接提交预约"
            )
            return (
                f"【排期与计费简报】设备 {eq.get('code', '#?')} {conflict_desc}；"
                f"期望时段按亚秒级向上取整计费为 {desired_cents} 分。"
                f"已为您筛出 {len(recs)} 个无冲突半开区间候选槽位，计价设备审批后支付窗口严格遵循 min(now+10m, start_time)。"
            )

        if intent == "PAYMENT_RECONCILE":
            total_lines = int(structured_facts.get("total_bill_lines_processed", 0))
            discrepancies = int(structured_facts.get("discrepancy_count", 0))
            ignored = int(structured_facts.get("ignored_non_success_count", 0))
            return (
                f"【T+1 资金对账简报】流式扫描账单 {total_lines} 行：检出需处置资金差账/卡单 {discrepancies} 项，"
                f"正常幂等忽略非 SUCCESS 回调 {ignored} 项。"
                "全部差账工单严格不触发设备下线（equipment_taken_offline=False），请管理员核验确认卡片后执行核销。"
            )

        return f"【LabFlow AI Ops 简报】已完成 {intent} 诊断（操作角色：{actor_role}）。"


class OpenAICompatibleOpsLLMClient:
    """支持通过环境变量接入 DeepSeek / OpenAI 兼容接口，异常时安全降级回 MockOpsLLMClient."""

    def __init__(
        self,
        *,
        api_key: str,
        base_url: str = "https://api.openai.com/v1",
        model: str = "gpt-4o-mini",
        timeout_seconds: float = 15.0,
    ) -> None:
        self._api_key = api_key
        self._base_url = base_url.rstrip("/")
        self._model = model
        self._timeout_seconds = timeout_seconds
        self._fallback = MockOpsLLMClient()

    @classmethod
    def from_env(cls) -> OpsLLMClient:
        api_key = os.getenv("LABFLOW_LLM_API_KEY", "").strip()
        if not api_key:
            return MockOpsLLMClient()
        return cls(
            api_key=api_key,
            base_url=os.getenv("LABFLOW_LLM_BASE_URL", "https://api.openai.com/v1"),
            model=os.getenv("LABFLOW_LLM_MODEL", "gpt-4o-mini"),
        )

    async def synthesize_brief(
        self, *, intent: str, actor_role: str, structured_facts: dict[str, Any]
    ) -> str:
        prompt = (
            "你是 LabFlow 高校实验室设备运维副驾驶。请用简洁中文（120字以内）总结以下结构化诊断结果，"
            "绝不编造未提供的数据，并强调高危写操作需人工确认：\n"
            f"intent={intent}, role={actor_role}, facts={structured_facts}"
        )
        try:
            async with httpx.AsyncClient(
                base_url=self._base_url,
                timeout=self._timeout_seconds,
                trust_env=False,
            ) as client:
                resp = await client.post(
                    "/chat/completions",
                    headers={"Authorization": f"Bearer {self._api_key}"},
                    json={
                        "model": self._model,
                        "temperature": 0.2,
                        "messages": [
                            {"role": "system", "content": "你是严谨的实验室智能运维助手。"},
                            {"role": "user", "content": prompt},
                        ],
                    },
                )
                resp.raise_for_status()
                body = resp.json()
                content = body["choices"][0]["message"]["content"]
                return str(content).strip()
        except Exception:
            return await self._fallback.synthesize_brief(
                intent=intent, actor_role=actor_role, structured_facts=structured_facts
            )
