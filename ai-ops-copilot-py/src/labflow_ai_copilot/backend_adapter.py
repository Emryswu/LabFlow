"""异步数据适配器：`LiveLabFlowAdapter` + 开箱即用 `SandboxLabFlowAdapter`.

设计亮点：
1. `LiveLabFlowAdapter` 使用 `httpx.AsyncClient(trust_env=False)` 直连本地 LabFlow Spring Boot 后端
   (`http://127.0.0.1:18080`)，免受系统代理干扰，并用 `@retry_with_jitter` 兜底抖动重试；
2. 并发拉取设备名录与预约数据时采用 `asyncio.gather(..., return_exceptions=True)`，复刻 LabFlow 前端
   `settle` 容错约定：当设备名录装饰接口失败时自动降级回退到 `#equipmentId` 占位快照并附带警告，
   绝不拖垮核心预约/工单诊断！
3. `SandboxLabFlowAdapter` 1:1 复刻 `DemoDataInitializer.java` 的 8 台实验室种子设备，
   并内置重叠预约（`PENDING`/`APPROVED`/`AWAITING_PAYMENT`/`PAID`/`REFUNDING`）和完整 T+1 差账场景，
   无需先启动 Java 服务即可体验全部端点与跑通单测！
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta, timezone
from typing import Any, Protocol

import httpx

from labflow_ai_copilot.decorators import retry_with_jitter
from labflow_ai_copilot.domain import DomainRuleViolation, PaymentIdempotency, ensure_utc, order_no_for
from labflow_ai_copilot.schemas import (
    EquipmentSnapshot,
    EquipmentStatus,
    LedgerRecord,
    LocalTransactionRecord,
    PaymentOrderSnapshot,
    PaymentOrderStatus,
    PaymentRequestSnapshot,
    PaymentRequestStatus,
    PaymentTransactionType,
    ReservationSnapshot,
    ReservationStatus,
)


@dataclass(slots=True)
class EquipmentScheduleBundle:
    """并发拉取结果包（支持名录降级回退到 `#equipmentId`）."""

    equipment: EquipmentSnapshot
    reservations: list[ReservationSnapshot]
    payment_orders: list[PaymentOrderSnapshot] = field(default_factory=list)
    degraded_warnings: list[str] = field(default_factory=list)


class LabFlowDataAdapter(Protocol):
    """LabFlow 后端数据访问协议."""

    async def fetch_equipment_schedule(
        self,
        equipment_id: int,
        *,
        now: datetime,
        window_start: datetime | None = None,
        window_end: datetime | None = None,
        bearer_token: str | None = None,
    ) -> EquipmentScheduleBundle: ...

    async def load_default_reconciliation_sample(
        self,
        *,
        settlement_date: str,
        now: datetime,
    ) -> tuple[list[str], LedgerRecord]: ...


def build_fallback_equipment(equipment_id: int) -> EquipmentSnapshot:
    """名录装饰查询失败时的优雅降级快照（对齐 AGENTS.md：回退到 #equipmentId）."""
    return EquipmentSnapshot(
        id=equipment_id,
        code=f"#{equipment_id}",
        name=f"设备 #{equipment_id}（名录暂不可用，已降级显示）",
        category="未知类别",
        location="未知位置",
        status=EquipmentStatus.AVAILABLE,
        hourly_price_cents=0,
        is_degraded_fallback=True,
    )


class SandboxLabFlowAdapter:
    """开箱即用的高保真内存沙箱（对齐 DemoDataInitializer 8 台设备 + 典型并发/支付场景）."""

    def __init__(self, reference_now: datetime | None = None) -> None:
        self._reference_now = ensure_utc(
            reference_now or datetime(2026, 12, 29, 8, 0, 0, tzinfo=timezone.utc)
        )
        self._equipment: dict[int, EquipmentSnapshot] = self._seed_equipment()

    @staticmethod
    def _seed_equipment() -> dict[int, EquipmentSnapshot]:
        items = [
            EquipmentSnapshot(
                id=1,
                code="SEM-201",
                name="场发射扫描电子显微镜",
                category="显微成像",
                location="材料楼 A208",
                manufacturer="ZEISS",
                model="GeminiSEM 300",
                responsible_person="周教授",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=12_000,
            ),
            EquipmentSnapshot(
                id=2,
                code="HPLC-105",
                name="高效液相色谱仪",
                category="分析检测",
                location="化学楼 B315",
                manufacturer="Agilent",
                model="1260 Infinity II",
                responsible_person="许老师",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=0,
            ),
            EquipmentSnapshot(
                id=3,
                code="XRD-302",
                name="X 射线衍射仪",
                category="结构分析",
                location="材料楼 A112",
                manufacturer="Rigaku",
                model="SmartLab SE",
                responsible_person="周教授",
                status=EquipmentStatus.MAINTENANCE,
                hourly_price_cents=8_000,
            ),
            EquipmentSnapshot(
                id=4,
                code="PCR-018",
                name="实时荧光定量 PCR 仪",
                category="生命科学",
                location="生科楼 C406",
                manufacturer="Bio-Rad",
                model="CFX96 Touch",
                responsible_person="梁老师",
                status=EquipmentStatus.MAINTENANCE,
                hourly_price_cents=0,
            ),
            EquipmentSnapshot(
                id=5,
                code="UV-077",
                name="紫外可见分光光度计",
                category="光谱分析",
                location="化学楼 B218",
                manufacturer="Shimadzu",
                model="UV-2600i",
                responsible_person="许老师",
                status=EquipmentStatus.MAINTENANCE,
                hourly_price_cents=0,
            ),
            EquipmentSnapshot(
                id=6,
                code="CENT-041",
                name="高速冷冻离心机",
                category="样品制备",
                location="生科楼 C213",
                manufacturer="Eppendorf",
                model="Centrifuge 5910 Ri",
                responsible_person="梁老师",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=0,
            ),
            EquipmentSnapshot(
                id=7,
                code="FTIR-126",
                name="傅里叶变换红外光谱仪",
                category="光谱分析",
                location="材料楼 A305",
                manufacturer="Thermo Fisher",
                model="Nicolet iS20",
                responsible_person="周教授",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=0,
            ),
            EquipmentSnapshot(
                id=8,
                code="AUTO-009",
                name="全自动生化分析仪",
                category="生命科学",
                location="生科楼 C118",
                manufacturer="Mindray",
                model="BS-430",
                responsible_person="梁老师",
                status=EquipmentStatus.AVAILABLE,
                hourly_price_cents=0,
            ),
        ]
        return {item.id: item for item in items}

    def _build_seed_schedule(
        self, equipment_id: int, now: datetime
    ) -> tuple[list[ReservationSnapshot], list[PaymentOrderSnapshot]]:
        """围绕给定 `now` 生成确定性的预约与订单样本，便于即时演示与测试."""
        base_day = ensure_utc(now).replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)

        if equipment_id == 1:
            # SEM-201（计价 12000 分/小时）：同时覆盖 PAID、AWAITING_PAYMENT、PENDING 重叠、REFUNDING
            reservations = [
                ReservationSnapshot(
                    id=101,
                    equipment_id=1,
                    requester_id=201,
                    requester_name="林同学",
                    purpose="纳米复合材料断面形貌观察",
                    start_time=base_day + timedelta(hours=9),
                    end_time=base_day + timedelta(hours=11),
                    status=ReservationStatus.PAID,
                ),
                ReservationSnapshot(
                    id=102,
                    equipment_id=1,
                    requester_id=202,
                    requester_name="周教授",
                    purpose="高温合金晶界微区分析",
                    start_time=base_day + timedelta(hours=13),
                    end_time=base_day + timedelta(hours=14, minutes=30),
                    status=ReservationStatus.AWAITING_PAYMENT,
                    payment_deadline=ensure_utc(now) + timedelta(minutes=8),
                ),
                ReservationSnapshot(
                    id=103,
                    equipment_id=1,
                    requester_id=203,
                    requester_name="陈同学",
                    purpose="与 101 重叠的待审批申请",
                    start_time=base_day + timedelta(hours=10),
                    end_time=base_day + timedelta(hours=12),
                    status=ReservationStatus.PENDING,
                ),
                ReservationSnapshot(
                    id=104,
                    equipment_id=1,
                    requester_id=204,
                    requester_name="赵同学",
                    purpose="已取消等待退款到账（不占时段但占配额）",
                    start_time=base_day + timedelta(hours=11),
                    end_time=base_day + timedelta(hours=13),
                    status=ReservationStatus.REFUNDING,
                ),
            ]
            orders = [
                PaymentOrderSnapshot(
                    order_no=order_no_for(101),
                    reservation_id=101,
                    equipment_id=1,
                    payer_id=201,
                    amount_cents=24_000,
                    paid_cents=24_000,
                    refunded_cents=0,
                    status=PaymentOrderStatus.PAID,
                ),
                PaymentOrderSnapshot(
                    order_no=order_no_for(102),
                    reservation_id=102,
                    equipment_id=1,
                    payer_id=202,
                    amount_cents=18_000,
                    paid_cents=0,
                    refunded_cents=0,
                    status=PaymentOrderStatus.AWAITING_PAYMENT,
                ),
                PaymentOrderSnapshot(
                    order_no=order_no_for(104),
                    reservation_id=104,
                    equipment_id=1,
                    payer_id=204,
                    amount_cents=24_000,
                    paid_cents=24_000,
                    refunded_cents=0,
                    status=PaymentOrderStatus.PAID,
                ),
            ]
            return reservations, orders

        if equipment_id == 2:
            # HPLC-105（免费设备）
            reservations = [
                ReservationSnapshot(
                    id=201,
                    equipment_id=2,
                    requester_id=201,
                    requester_name="林同学",
                    purpose="咖啡因标准曲线及未知样品测定",
                    start_time=base_day + timedelta(hours=10),
                    end_time=base_day + timedelta(hours=12),
                    status=ReservationStatus.APPROVED,
                ),
                ReservationSnapshot(
                    id=202,
                    equipment_id=2,
                    requester_id=205,
                    requester_name="吴同学",
                    purpose="有机样品定量分析（待审批）",
                    start_time=base_day + timedelta(hours=11),
                    end_time=base_day + timedelta(hours=13),
                    status=ReservationStatus.PENDING,
                ),
            ]
            return reservations, []

        return [], []

    async def fetch_equipment_schedule(
        self,
        equipment_id: int,
        *,
        now: datetime,
        window_start: datetime | None = None,
        window_end: datetime | None = None,
        bearer_token: str | None = None,
    ) -> EquipmentScheduleBundle:
        equipment = self._equipment.get(equipment_id) or build_fallback_equipment(equipment_id)
        reservations, orders = self._build_seed_schedule(equipment_id, now)
        warnings: list[str] = []
        if equipment.is_degraded_fallback:
            warnings.append(f"演示沙箱未找到设备 #{equipment_id}，已按降级编号回退展示。")
        return EquipmentScheduleBundle(
            equipment=equipment,
            reservations=reservations,
            payment_orders=orders,
            degraded_warnings=warnings,
        )

    async def load_default_reconciliation_sample(
        self,
        *,
        settlement_date: str,
        now: datetime,
    ) -> tuple[list[str], LedgerRecord]:
        """内置覆盖 LabFlow 全部 5 类典型 T+1 对账与退款卡单场景的演示账单."""
        bill_time = datetime.combine(date.fromisoformat(settlement_date), time(12), tzinfo=timezone.utc)
        start_passed = bill_time - timedelta(hours=1)

        bill_lines = [
            "channel_txn_id,order_no,type,amount_cents,status,occurred_at",
            # 1. 回调丢失：渠道成功扣款 24000 分，本地流水缺失
            f"CH-9001,LF00000101,PAYMENT,24000,SUCCESS,{bill_time.isoformat()}",
            # 2. 渠道 FAILED 通知：应正常忽略，不误报差账
            f"CH-9002,LF00000102,PAYMENT,18000,FAILED,{bill_time.isoformat()}",
            # 3. 金额不一致：渠道净收 12000，本地流水记录 10000
            f"CH-9003,LF00000103,PAYMENT,12000,SUCCESS,{bill_time.isoformat()}",
            # 4. 晚于 start_time 的退款（只记退款不改 PAID 状态）
            f"CH-9004,LF00000105,PAYMENT,8000,SUCCESS,{(start_passed - timedelta(hours=2)).isoformat()}",
            f"CH-9005,LF00000105,REFUND,8000,SUCCESS,{bill_time.isoformat()}",
            # 5. 卡单 REFUNDING：渠道只有原支付（双边报平），但出站退款 ABANDONED
            f"CH-9006,LF00000104,PAYMENT,24000,SUCCESS,{(bill_time - timedelta(hours=3)).isoformat()}",
        ]

        ledger = LedgerRecord(
            orders=[
                PaymentOrderSnapshot(
                    order_no="LF00000101",
                    reservation_id=101,
                    equipment_id=1,
                    payer_id=201,
                    amount_cents=24_000,
                    paid_cents=0,
                    refunded_cents=0,
                    status=PaymentOrderStatus.AWAITING_PAYMENT,
                ),
                PaymentOrderSnapshot(
                    order_no="LF00000102",
                    reservation_id=102,
                    equipment_id=1,
                    payer_id=202,
                    amount_cents=18_000,
                    paid_cents=0,
                    refunded_cents=0,
                    status=PaymentOrderStatus.AWAITING_PAYMENT,
                ),
                PaymentOrderSnapshot(
                    order_no="LF00000103",
                    reservation_id=103,
                    equipment_id=1,
                    payer_id=203,
                    amount_cents=12_000,
                    paid_cents=10_000,
                    refunded_cents=0,
                    status=PaymentOrderStatus.AWAITING_PAYMENT,
                ),
                PaymentOrderSnapshot(
                    order_no="LF00000104",
                    reservation_id=104,
                    equipment_id=1,
                    payer_id=204,
                    amount_cents=24_000,
                    paid_cents=24_000,
                    refunded_cents=0,
                    status=PaymentOrderStatus.PAID,
                ),
                PaymentOrderSnapshot(
                    order_no="LF00000105",
                    reservation_id=105,
                    equipment_id=3,
                    payer_id=205,
                    amount_cents=8_000,
                    paid_cents=8_000,
                    refunded_cents=8_000,
                    status=PaymentOrderStatus.REFUNDED,
                ),
            ],
            transactions=[
                LocalTransactionRecord(
                    order_no="LF00000103",
                    idempotency_key=PaymentIdempotency.payment("LF00000103"),
                    type=PaymentTransactionType.PAYMENT,
                    amount_cents=10_000,
                    channel_txn_id="CH-9003",
                    status="SUCCESS",
                    occurred_at=bill_time,
                ),
                LocalTransactionRecord(
                    order_no="LF00000104",
                    idempotency_key=PaymentIdempotency.payment("LF00000104"),
                    type=PaymentTransactionType.PAYMENT,
                    amount_cents=24_000,
                    channel_txn_id="CH-9006",
                    status="SUCCESS",
                    occurred_at=bill_time - timedelta(hours=3),
                ),
                LocalTransactionRecord(
                    order_no="LF00000105",
                    idempotency_key=PaymentIdempotency.payment("LF00000105"),
                    type=PaymentTransactionType.PAYMENT,
                    amount_cents=8_000,
                    channel_txn_id="CH-9004",
                    status="SUCCESS",
                    occurred_at=start_passed - timedelta(hours=2),
                ),
                LocalTransactionRecord(
                    order_no="LF00000105",
                    idempotency_key=PaymentIdempotency.late_payment_refund("LF00000105"),
                    type=PaymentTransactionType.REFUND,
                    amount_cents=8_000,
                    channel_txn_id="CH-9005",
                    status="SUCCESS",
                    occurred_at=bill_time,
                ),
            ],
            outbound_requests=[
                PaymentRequestSnapshot(
                    idempotency_key=PaymentIdempotency.cancellation_refund("LF00000104"),
                    order_no="LF00000104",
                    type=PaymentTransactionType.REFUND,
                    amount_cents=24_000,
                    status=PaymentRequestStatus.ABANDONED,
                    attempts=5,
                    channel_attempt=2,
                    last_error="渠道网关连续拒绝，重试预算已耗尽",
                ),
            ],
            reservations=[
                ReservationSnapshot(
                    id=104,
                    equipment_id=1,
                    requester_id=204,
                    requester_name="赵同学",
                    purpose="SEM 样品分析（已取消待退款）",
                    start_time=ensure_utc(now) + timedelta(hours=5),
                    end_time=ensure_utc(now) + timedelta(hours=7),
                    status=ReservationStatus.REFUNDING,
                ),
                ReservationSnapshot(
                    id=105,
                    equipment_id=3,
                    requester_id=205,
                    requester_name="孙同学",
                    purpose="XRD 晶体衍射（已开始后退款）",
                    start_time=start_passed,
                    end_time=start_passed + timedelta(hours=1),
                    status=ReservationStatus.PAID,
                ),
            ],
        )
        return bill_lines, ledger


class LiveLabFlowAdapter:
    """直连真实 LabFlow Spring Boot 后端 (`http://127.0.0.1:18080`) 的异步并发适配器."""

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:18080",
        *,
        timeout_seconds: float = 5.0,
        client: httpx.AsyncClient | None = None,
    ) -> None:
        self._base_url = base_url.rstrip("/")
        self._timeout_seconds = timeout_seconds
        self._external_client = client

    def _headers(self, bearer_token: str | None) -> dict[str, str]:
        headers = {"Accept": "application/json"}
        if bearer_token:
            headers["Authorization"] = f"Bearer {bearer_token}"
        return headers

    @retry_with_jitter(
        max_attempts=3,
        base_delay_ms=40.0,
        retry_on=(httpx.TransportError, httpx.TimeoutException),
    )
    async def _get_json(
        self,
        client: httpx.AsyncClient,
        path: str,
        *,
        params: dict[str, Any] | None = None,
        bearer_token: str | None = None,
    ) -> Any:
        response = await client.get(
            path,
            params=params,
            headers=self._headers(bearer_token),
        )
        response.raise_for_status()
        return response.json()

    async def _fetch_equipment_directory(
        self,
        client: httpx.AsyncClient,
        equipment_id: int,
        bearer_token: str | None,
    ) -> EquipmentSnapshot:
        """查询设备名录（装饰性查询：允许失败并在上层 settle 优雅降级）."""
        data = await self._get_json(
            client,
            "/api/equipment",
            params={"size": 100},
            bearer_token=bearer_token,
        )
        items = data.get("content", data) if isinstance(data, dict) else data
        for row in items:
            if int(row["id"]) == equipment_id:
                return EquipmentSnapshot(
                    id=int(row["id"]),
                    code=str(row["code"]),
                    name=str(row["name"]),
                    category=str(row.get("category") or "通用设备"),
                    location=str(row.get("location") or "未知位置"),
                    manufacturer=str(row.get("manufacturer") or ""),
                    model=str(row.get("model") or ""),
                    responsible_person=str(row.get("responsiblePerson") or ""),
                    status=EquipmentStatus(row["status"]),
                    hourly_price_cents=int(row.get("hourlyPriceCents", 0)),
                )
        return build_fallback_equipment(equipment_id)

    async def _fetch_reservations(
        self,
        client: httpx.AsyncClient,
        equipment_id: int,
        window_start: datetime | None,
        window_end: datetime | None,
        bearer_token: str | None,
    ) -> list[ReservationSnapshot]:
        params: dict[str, Any] = {"equipmentId": equipment_id, "size": 100}
        if window_start is not None:
            params["from"] = ensure_utc(window_start).isoformat()
        if window_end is not None:
            params["to"] = ensure_utc(window_end).isoformat()

        data = await self._get_json(
            client,
            "/api/reservations",
            params=params,
            bearer_token=bearer_token,
        )
        items = data.get("content", data) if isinstance(data, dict) else data
        result: list[ReservationSnapshot] = []
        for row in items:
            result.append(
                ReservationSnapshot(
                    id=int(row["id"]),
                    equipment_id=int(row["equipmentId"]),
                    requester_id=int(row["requesterId"]),
                    requester_name=str(row.get("requesterName") or ""),
                    purpose=str(row.get("purpose") or ""),
                    start_time=datetime.fromisoformat(
                        str(row["startTime"]).replace("Z", "+00:00")
                    ),
                    end_time=datetime.fromisoformat(
                        str(row["endTime"]).replace("Z", "+00:00")
                    ),
                    status=ReservationStatus(row["status"]),
                    payment_deadline=(
                        datetime.fromisoformat(
                            str(row["paymentDeadline"]).replace("Z", "+00:00")
                        )
                        if row.get("paymentDeadline")
                        else None
                    ),
                )
            )
        return result

    async def fetch_equipment_schedule(
        self,
        equipment_id: int,
        *,
        now: datetime,
        window_start: datetime | None = None,
        window_end: datetime | None = None,
        bearer_token: str | None = None,
    ) -> EquipmentScheduleBundle:
        """并发请求主预约数据与设备名录，复刻前端 `settle` 容错：名录失败不拖垮核心诊断."""
        if self._external_client is not None:
            return await self._fetch_with_client(
                self._external_client,
                equipment_id,
                window_start=window_start,
                window_end=window_end,
                bearer_token=bearer_token,
            )

        async with httpx.AsyncClient(
            base_url=self._base_url,
            timeout=self._timeout_seconds,
            trust_env=False,
        ) as client:
            return await self._fetch_with_client(
                client,
                equipment_id,
                window_start=window_start,
                window_end=window_end,
                bearer_token=bearer_token,
            )

    async def _fetch_with_client(
        self,
        client: httpx.AsyncClient,
        equipment_id: int,
        *,
        window_start: datetime | None,
        window_end: datetime | None,
        bearer_token: str | None,
    ) -> EquipmentScheduleBundle:
        # 并发隔离：主预约请求 + 装饰性设备名录请求并行，互不阻断
        reservations_result, equipment_result = await asyncio.gather(
            self._fetch_reservations(
                client, equipment_id, window_start, window_end, bearer_token
            ),
            self._fetch_equipment_directory(client, equipment_id, bearer_token),
            return_exceptions=True,
        )

        if isinstance(reservations_result, BaseException):
            raise reservations_result

        warnings: list[str] = []
        if isinstance(equipment_result, BaseException):
            equipment = build_fallback_equipment(equipment_id)
            warnings.append(
                f"设备名录装饰接口暂不可用（{type(equipment_result).__name__}），"
                f"已按 LabFlow settle 容错策略回退为 {equipment.code}，核心排期/工单诊断不受影响。"
            )
        else:
            equipment = equipment_result

        return EquipmentScheduleBundle(
            equipment=equipment,
            reservations=reservations_result,
            payment_orders=[],
            degraded_warnings=warnings,
        )

    async def load_default_reconciliation_sample(
        self,
        *,
        settlement_date: str,
        now: datetime,
    ) -> tuple[list[str], LedgerRecord]:
        raise DomainRuleViolation(
            "MISSING_RECONCILIATION_INPUTS",
            "Live reconciliation requires explicit channel bill lines and ledger",
            http_status=400,
        )
