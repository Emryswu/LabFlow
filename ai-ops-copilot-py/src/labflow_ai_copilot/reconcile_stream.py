"""多级 `yield` 生成器管道：流式 T+1 账单对账与 LabFlow 差账根因分类器.

设计亮点：
1. 真正的多级生成器管道（解析层 -> 状态过滤层 -> 差账归因层），逐行流式消费 JSONL / CSV，
   无需把整个 T+1 账单文件一次性读入内存；
2. 严格对齐 LabFlow `ReconciliationService` 与 `PaymentCallbackService`：
   - 仅 `status == "SUCCESS"` 参与资金净额折算；渠道 `FAILED` 通知被归类为 `NON_SUCCESS_IGNORED_OK`
     （`is_discrepancy=False`），绝不误报资金差账；
   - 比「本地流水实际记了多少」而非「订单应收多少」；
   - 遍历渠道订单与本地流水订单的并集；
   - 精准检出 `REFUNDING` + `ABANDONED`/`OBSOLETE` 导致的配额卡死；
   - 精准检出发生在 `start_time` 之后的晚到退款（按 LabFlow 规则只记退款不改 PAID 状态）；
   - 差账工单永远标记 `equipment_taken_offline=False`（绝不因财务对账下线无辜设备！）。
"""

from __future__ import annotations

import json
from collections import defaultdict
from collections.abc import Iterable, Iterator
from datetime import date, datetime

from labflow_ai_copilot.domain import (
    OUTBOUND_DISCREPANCY_KEY_PREFIX,
    PaymentIdempotency,
    ensure_utc,
    should_cancel_paid_reservation_on_full_refund,
)
from labflow_ai_copilot.schemas import (
    ChannelBillEntry,
    LedgerRecord,
    PaymentOrderStatus,
    PaymentRequestSnapshot,
    PaymentRequestStatus,
    PaymentTransactionType,
    ReconcileFinding,
    ReconcileFindingKind,
    ReservationStatus,
)

UNSETTLED_ORDER_STATUSES: frozenset[PaymentOrderStatus] = frozenset(
    {PaymentOrderStatus.AWAITING_PAYMENT, PaymentOrderStatus.CLOSED}
)


def iter_channel_bill_entries(lines: Iterable[str]) -> Iterator[ChannelBillEntry]:
    """第 1 级生成器：流式解析 JSONL 或 LabFlow `ChannelBillFile` CSV 账单行.

    CSV 格式对齐 `com.arthur.labops.payment.channel.ChannelBillFile`:
    `channel_txn_id,order_no,type,amount_cents,status,occurred_at`
    """
    for raw_line in lines:
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("channel_txn_id"):
            continue
        if line.startswith("{"):
            payload = json.loads(line)
            yield ChannelBillEntry.model_validate(payload)
            continue

        parts = [part.strip() for part in line.split(",")]
        if len(parts) != 6:
            raise ValueError(f"非法的渠道账单 CSV 行（应为 6 列）: {line}")
        yield ChannelBillEntry(
            channel_txn_id=parts[0],
            order_no=parts[1],
            type=PaymentTransactionType(parts[2]),
            amount_cents=int(parts[3]),
            status=parts[4],
            occurred_at=datetime.fromisoformat(parts[5].replace("Z", "+00:00")),
        )


def filter_channel_entries(
    entries: Iterable[ChannelBillEntry],
) -> Iterator[tuple[ChannelBillEntry, bool]]:
    """第 2 级生成器：区分渠道 `SUCCESS` 有效资金行与非成功通知行（如 `FAILED`）.

    产出 `(entry, is_success)`，供下游决定折算净额或发出 `NON_SUCCESS_IGNORED_OK` 审计记录。
    """
    for entry in entries:
        yield entry, entry.status.upper() == "SUCCESS"


def _signed_cents(tx_type: PaymentTransactionType, amount_cents: int) -> int:
    return -amount_cents if tx_type == PaymentTransactionType.REFUND else amount_cents


def _pick_relevant_outbound_request(
    requests: list[PaymentRequestSnapshot],
) -> PaymentRequestSnapshot | None:
    """优先挑选卡在 ABANDONED / OBSOLETE / FAILED 的出站请求，其次返回最近一条."""
    priority = {
        PaymentRequestStatus.ABANDONED: 0,
        PaymentRequestStatus.OBSOLETE: 1,
        PaymentRequestStatus.FAILED: 2,
        PaymentRequestStatus.SENT: 3,
        PaymentRequestStatus.PENDING: 4,
    }
    if not requests:
        return None
    return min(requests, key=lambda req: priority.get(req.status, 99))


def stream_reconciliation_findings(
    bill_lines: Iterable[str],
    ledger: LedgerRecord,
    *,
    settlement_date: str,
    now: datetime,
) -> Iterator[ReconcileFinding]:
    """第 3 级生成器：流式消费渠道账单并与本地流水/订单/出站请求/预约对照，逐条 yield 诊断结论."""
    current = ensure_utc(now)
    settlement_day = date.fromisoformat(settlement_date)

    order_map = {order.order_no: order for order in ledger.orders}
    reservation_map = {res.id: res for res in ledger.reservations}

    local_net_by_order: dict[str, int] = defaultdict(int)
    local_txs_by_order: dict[str, list] = defaultdict(list)
    for tx in ledger.transactions:
        if ensure_utc(tx.occurred_at).date() != settlement_day or tx.status.upper() != "SUCCESS":
            continue
        local_net_by_order[tx.order_no] += _signed_cents(tx.type, tx.amount_cents)
        local_txs_by_order[tx.order_no].append(tx)

    outbound_by_order: dict[str, list[PaymentRequestSnapshot]] = defaultdict(list)
    for req in ledger.outbound_requests:
        outbound_by_order[req.order_no].append(req)

    # 1) 流式扫描渠道账单：即时产出 NON_SUCCESS_IGNORED_OK 与 LATE_REFUND_AFTER_START，
    #    同时聚合每个订单的渠道净额（只统计 SUCCESS）
    channel_net_by_order: dict[str, int] = defaultdict(int)
    channel_success_entries_by_order: dict[str, list[ChannelBillEntry]] = defaultdict(list)
    seen_late_refund_orders: set[str] = set()

    for entry, is_success in filter_channel_entries(iter_channel_bill_entries(bill_lines)):
        if ensure_utc(entry.occurred_at).date() != settlement_day:
            continue
        if not is_success:
            outbound = _pick_relevant_outbound_request(outbound_by_order.get(entry.order_no, []))
            idem_key = outbound.idempotency_key if outbound else None
            yield ReconcileFinding(
                kind=ReconcileFindingKind.NON_SUCCESS_IGNORED_OK,
                is_discrepancy=False,
                order_no=entry.order_no,
                discrepancy_key=None,
                channel_net_cents=0,
                local_net_cents=local_net_by_order.get(entry.order_no, 0),
                delta_cents=0,
                idempotency_key=idem_key,
                intent_meaning=(
                    PaymentIdempotency.describe_intent(idem_key) if idem_key else None
                ),
                root_cause=(
                    f"渠道流水 {entry.channel_txn_id} 状态为 {entry.status}（非 SUCCESS），"
                    "按 LabFlow 回调规则不计入本地流水且返回 200 停止重投，属正常幂等忽略。"
                ),
                recommended_sop=(
                    "无需创建差账工单；若对应出站请求停在 SENT/FAILED，请核验系统是否已递增 channelAttempt (#n) 重新投递。"
                ),
                affects_user_quota=False,
                equipment_taken_offline=False,
            )
            continue

        channel_net_by_order[entry.order_no] += _signed_cents(entry.type, entry.amount_cents)
        channel_success_entries_by_order[entry.order_no].append(entry)

        # 检查是否属于「预约已开始（occurred_at / now >= start_time）后的全额/晚到退款」
        if entry.type == PaymentTransactionType.REFUND and entry.order_no not in seen_late_refund_orders:
            order = order_map.get(entry.order_no)
            res = reservation_map.get(order.reservation_id) if order else None
            if res is not None and not should_cancel_paid_reservation_on_full_refund(
                res.start_time, entry.occurred_at
            ):
                seen_late_refund_orders.add(entry.order_no)
                ref_key = PaymentIdempotency.late_payment_refund(entry.order_no)
                yield ReconcileFinding(
                    kind=ReconcileFindingKind.LATE_REFUND_AFTER_START,
                    is_discrepancy=False,
                    order_no=entry.order_no,
                    discrepancy_key=f"{settlement_date}|{entry.order_no}|LATE_REFUND_AFTER_START",
                    channel_net_cents=channel_net_by_order[entry.order_no],
                    local_net_cents=local_net_by_order.get(entry.order_no, 0),
                    delta_cents=0,
                    idempotency_key=ref_key,
                    intent_meaning=PaymentIdempotency.describe_intent(ref_key),
                    root_cause=(
                        f"退款发生时间 {ensure_utc(entry.occurred_at).isoformat()} 不早于预约开始时间 "
                        f"{ensure_utc(res.start_time).isoformat()}（参考检查时刻 {current.isoformat()}）。"
                        "按 LabFlow 规则，已开始（含恰好 start_time）或已结束的 PAID 预约只记退款，不改变预约 PAID 状态与版本号。"
                    ),
                    recommended_sop=(
                        "核对支付流水与订单 REFUNDED/PARTIALLY_REFUNDED 净额即可；严禁手工将已开始预约强改 CANCELLED。"
                    ),
                    affects_user_quota=False,
                    equipment_taken_offline=False,
                )

    # 2) 检测「出站退款耗尽/作废导致预约卡在 REFUNDING 占配额」
    #    注意：LabFlow README 特别指出这类场景两边账本可能「报平」（渠道没收到退款，本地也没记退款），
    #    所以必须独立扫描 outbound_requests + reservations！
    emitted_stuck_orders: set[str] = set()
    for order_no, reqs in outbound_by_order.items():
        order = order_map.get(order_no)
        res = reservation_map.get(order.reservation_id) if order else None
        if res is None or res.status != ReservationStatus.REFUNDING:
            continue
        for req in reqs:
            if (
                req.type == PaymentTransactionType.REFUND
                and req.status in (PaymentRequestStatus.ABANDONED, PaymentRequestStatus.OBSOLETE)
            ):
                emitted_stuck_orders.add(order_no)
                yield ReconcileFinding(
                    kind=ReconcileFindingKind.STUCK_REFUNDING_OUTBOUND_EXHAUSTED,
                    is_discrepancy=True,
                    order_no=order_no,
                    discrepancy_key=f"{OUTBOUND_DISCREPANCY_KEY_PREFIX}{req.idempotency_key}",
                    channel_net_cents=channel_net_by_order.get(order_no, 0),
                    local_net_cents=local_net_by_order.get(order_no, 0),
                    delta_cents=req.amount_cents,
                    idempotency_key=req.idempotency_key,
                    intent_meaning=PaymentIdempotency.describe_intent(req.idempotency_key),
                    root_cause=(
                        f"预约 #{res.id} 处于 REFUNDING（不占设备时段但持续占用用户 20 条未关闭配额），"
                        f"其关联出站退款请求 {req.idempotency_key} 已进入 {req.status.value}"
                        f"（重试 {req.attempts} 次，最后错误：{req.last_error or '无'}）。"
                        "此类卡单在 T+1 双边净额上可能看似平账，必须由出站状态主动检出！"
                    ),
                    recommended_sop=(
                        f"1) 管理员核查渠道真实退款流水；2) 确认人工/线下退款完成后，关闭对应差账工单"
                        f"（discrepancy_key={OUTBOUND_DISCREPANCY_KEY_PREFIX}{req.idempotency_key}），"
                        "触发 WorkOrderService 将 REFUNDING 预约核销为 CANCELLED 并释放用户配额。"
                    ),
                    affects_user_quota=True,
                    equipment_taken_offline=False,
                )

    # 3) 按「渠道订单号 ∪ 本地流水订单号」并集逐笔比对（对齐 ReconciliationService.reconcile）
    union_orders = list(
        dict.fromkeys([*channel_net_by_order.keys(), *local_net_by_order.keys()])
    )
    for order_no in union_orders:
        channel_net = channel_net_by_order.get(order_no, 0)
        local_net = local_net_by_order.get(order_no, 0)
        order = order_map.get(order_no)
        outbound = _pick_relevant_outbound_request(outbound_by_order.get(order_no, []))
        idem_key = outbound.idempotency_key if outbound else PaymentIdempotency.payment(order_no)

        if channel_net != local_net:
            if local_net == 0 and channel_net != 0:
                yield ReconcileFinding(
                    kind=ReconcileFindingKind.CALLBACK_LOST_CHANNEL_SUCCESS,
                    is_discrepancy=True,
                    order_no=order_no,
                    discrepancy_key=f"{settlement_date}|{order_no}|MISSING_LOCALLY",
                    channel_net_cents=channel_net,
                    local_net_cents=local_net,
                    delta_cents=channel_net - local_net,
                    idempotency_key=idem_key,
                    intent_meaning=PaymentIdempotency.describe_intent(idem_key),
                    root_cause=(
                        f"渠道 T+1 账单已结算净额 {channel_net} 分，但本地 payment_transactions 无对应 SUCCESS 流水"
                        "（可能为渠道回调丢失，或因金额不合规被 PaymentCallbackService 刻意拒记）。"
                    ),
                    recommended_sop=(
                        "核验渠道回调投递日志与金额不变量校验审计记录；若金额合规属回调丢失，补录/重放回调；"
                        "否则由管理员在差账工单（category=PAYMENT_DISCREPANCY，不置设备维护）中挂账核销。"
                    ),
                    affects_user_quota=False,
                    equipment_taken_offline=False,
                )
            elif channel_net == 0 and local_net != 0:
                yield ReconcileFinding(
                    kind=ReconcileFindingKind.MISSING_IN_CHANNEL,
                    is_discrepancy=True,
                    order_no=order_no,
                    discrepancy_key=f"{settlement_date}|{order_no}|MISSING_IN_CHANNEL",
                    channel_net_cents=channel_net,
                    local_net_cents=local_net,
                    delta_cents=channel_net - local_net,
                    idempotency_key=idem_key,
                    intent_meaning=PaymentIdempotency.describe_intent(idem_key),
                    root_cause=(
                        f"本地流水记录净额 {local_net} 分，但渠道 T+1 账单中无对应结算记录（或已被全额冲正抵消）。"
                    ),
                    recommended_sop=(
                        "检查渠道原始回执与账期 UTC 切口（occurredAt 是否跨日）；确认异常后开具差账工单交管理员核查。"
                    ),
                    affects_user_quota=False,
                    equipment_taken_offline=False,
                )
            else:
                yield ReconcileFinding(
                    kind=ReconcileFindingKind.AMOUNT_MISMATCH,
                    is_discrepancy=True,
                    order_no=order_no,
                    discrepancy_key=f"{settlement_date}|{order_no}|AMOUNT_MISMATCH",
                    channel_net_cents=channel_net,
                    local_net_cents=local_net,
                    delta_cents=channel_net - local_net,
                    idempotency_key=idem_key,
                    intent_meaning=PaymentIdempotency.describe_intent(idem_key),
                    root_cause=(
                        f"双方均有记录但净额不一致：渠道净额 {channel_net} 分 vs 本地流水净额 {local_net} 分"
                        f"（差额 {channel_net - local_net} 分）。可能存在部分退款未回流、金额篡改拒记或线下手工退补。"
                    ),
                    recommended_sop=(
                        "逐笔核对渠道交易号与本地 payment_transactions；禁止覆盖历史流水，"
                        "按 discrepancy_key 幂等创建管理员差账工单处理。"
                    ),
                    affects_user_quota=False,
                    equipment_taken_offline=False,
                )
            continue

        # 金额一致时仍检查本地订单状态是否矛盾（对齐 ReconciliationService STATUS_MISMATCH）
        if (
            order is not None
            and channel_net > 0
            and order.status in UNSETTLED_ORDER_STATUSES
            and order_no not in emitted_stuck_orders
        ):
            yield ReconcileFinding(
                kind=ReconcileFindingKind.STATUS_MISMATCH,
                is_discrepancy=True,
                order_no=order_no,
                discrepancy_key=f"{settlement_date}|{order_no}|STATUS_MISMATCH",
                channel_net_cents=channel_net,
                local_net_cents=local_net,
                delta_cents=0,
                idempotency_key=idem_key,
                intent_meaning=PaymentIdempotency.describe_intent(idem_key),
                root_cause=(
                    f"渠道与本地流水净额一致（{channel_net} 分），但本地支付订单 {order_no} 仍停留在未结状态 "
                    f"{order.status.value}（可能流水折算或晚到退款补偿链异常）。"
                ),
                recommended_sop=(
                    "检查该订单是否属于支付窗口关闭后的晚到支付（应转 REFUND_DUE 并入队 :REF:LATE），"
                    "由管理员核对后修复订单终态。"
                ),
                affects_user_quota=False,
                equipment_taken_offline=False,
            )
