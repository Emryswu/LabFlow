"""多级 `yield` 生成器流式 T+1 对账与差账根因分类测试."""

from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

from labflow_ai_copilot.domain import PaymentIdempotency
from labflow_ai_copilot.reconcile_stream import (
    iter_channel_bill_entries,
    stream_reconciliation_findings,
)
from labflow_ai_copilot.schemas import (
    LedgerRecord,
    LocalTransactionRecord,
    PaymentOrderSnapshot,
    PaymentOrderStatus,
    PaymentRequestSnapshot,
    PaymentRequestStatus,
    PaymentTransactionType,
    ReconcileFindingKind,
    ReservationSnapshot,
    ReservationStatus,
)

UTC = timezone.utc


def test_stream_reconciler_detects_all_labflow_discrepancy_patterns_from_csv_and_jsonl() -> None:
    """一次性验证全部 5+ 类典型对账与卡单场景，同时兼容 CSV 与 JSONL 混合流式输入."""
    now = datetime(2026, 12, 29, 2, 0, 0, tzinfo=UTC)
    bill_ts = datetime(2026, 12, 28, 10, 0, 0, tzinfo=UTC)
    start_before_refund = datetime(2026, 12, 28, 9, 0, 0, tzinfo=UTC)

    # 生成器惰性输入（混合 CSV + JSONL）
    def lazy_bill_lines():
        yield "channel_txn_id,order_no,type,amount_cents,status,occurred_at"
        # 1. 回调丢失：渠道 SUCCESS，本地无流水
        yield f"CH-1,LF00000001,PAYMENT,12000,SUCCESS,{bill_ts.isoformat()}"
        # 2. 渠道 FAILED：应正常忽略，绝不报差账
        yield f"CH-2,LF00000002,PAYMENT,8000,FAILED,{bill_ts.isoformat()}"
        # 3. 金额不一致（JSONL 行测试混合解析）：渠道 12000 vs 本地 10000
        yield json.dumps(
            {
                "channel_txn_id": "CH-3",
                "order_no": "LF00000003",
                "type": "PAYMENT",
                "amount_cents": 12000,
                "status": "SUCCESS",
                "occurred_at": bill_ts.isoformat(),
            }
        )
        # 4. 晚于 start_time 的全额退款（只记退款不改 PAID 状态）
        yield f"CH-4,LF00000004,PAYMENT,6000,SUCCESS,{(start_before_refund - timedelta(hours=1)).isoformat()}"
        yield f"CH-5,LF00000004,REFUND,6000,SUCCESS,{bill_ts.isoformat()}"
        # 5. 双边报平但预约卡在 REFUNDING + 出站退款 ABANDONED
        yield f"CH-6,LF00000005,PAYMENT,24000,SUCCESS,{bill_ts.isoformat()}"
        # 6. 状态矛盾（STATUS_MISMATCH）：双边净额同为 5000，但本地订单停在 AWAITING_PAYMENT
        yield f"CH-7,LF00000006,PAYMENT,5000,SUCCESS,{bill_ts.isoformat()}"

    ledger = LedgerRecord(
        orders=[
            PaymentOrderSnapshot(
                order_no="LF00000001", reservation_id=1, equipment_id=1, payer_id=201,
                amount_cents=12_000, paid_cents=0, status=PaymentOrderStatus.AWAITING_PAYMENT,
            ),
            PaymentOrderSnapshot(
                order_no="LF00000002", reservation_id=2, equipment_id=1, payer_id=202,
                amount_cents=8_000, paid_cents=0, status=PaymentOrderStatus.AWAITING_PAYMENT,
            ),
            PaymentOrderSnapshot(
                order_no="LF00000003", reservation_id=3, equipment_id=1, payer_id=203,
                amount_cents=12_000, paid_cents=10_000, status=PaymentOrderStatus.AWAITING_PAYMENT,
            ),
            PaymentOrderSnapshot(
                order_no="LF00000004", reservation_id=4, equipment_id=3, payer_id=204,
                amount_cents=6_000, paid_cents=6_000, refunded_cents=6_000, status=PaymentOrderStatus.REFUNDED,
            ),
            PaymentOrderSnapshot(
                order_no="LF00000005", reservation_id=5, equipment_id=1, payer_id=205,
                amount_cents=24_000, paid_cents=24_000, refunded_cents=0, status=PaymentOrderStatus.PAID,
            ),
            PaymentOrderSnapshot(
                order_no="LF00000006", reservation_id=6, equipment_id=1, payer_id=206,
                amount_cents=5_000, paid_cents=0, refunded_cents=0, status=PaymentOrderStatus.AWAITING_PAYMENT,
            ),
        ],
        transactions=[
            LocalTransactionRecord(
                order_no="LF00000003", idempotency_key="LF00000003:PAY",
                type=PaymentTransactionType.PAYMENT, amount_cents=10_000,
                channel_txn_id="CH-3", status="SUCCESS", occurred_at=bill_ts,
            ),
            LocalTransactionRecord(
                order_no="LF00000004", idempotency_key="LF00000004:PAY",
                type=PaymentTransactionType.PAYMENT, amount_cents=6_000,
                channel_txn_id="CH-4", status="SUCCESS", occurred_at=start_before_refund - timedelta(hours=1),
            ),
            LocalTransactionRecord(
                order_no="LF00000004", idempotency_key="LF00000004:REF:LATE",
                type=PaymentTransactionType.REFUND, amount_cents=6_000,
                channel_txn_id="CH-5", status="SUCCESS", occurred_at=bill_ts,
            ),
            LocalTransactionRecord(
                order_no="LF00000005", idempotency_key="LF00000005:PAY",
                type=PaymentTransactionType.PAYMENT, amount_cents=24_000,
                channel_txn_id="CH-6", status="SUCCESS", occurred_at=bill_ts,
            ),
            LocalTransactionRecord(
                order_no="LF00000006", idempotency_key="LF00000006:PAY",
                type=PaymentTransactionType.PAYMENT, amount_cents=5_000,
                channel_txn_id="CH-7", status="SUCCESS", occurred_at=bill_ts,
            ),
            # 7. 本地有记录但渠道账单缺失（MISSING_IN_CHANNEL）
            LocalTransactionRecord(
                order_no="LF00000007", idempotency_key="LF00000007:PAY",
                type=PaymentTransactionType.PAYMENT, amount_cents=9_000,
                channel_txn_id="CH-LOCAL-ONLY", status="SUCCESS", occurred_at=bill_ts,
            ),
        ],
        outbound_requests=[
            PaymentRequestSnapshot(
                idempotency_key=PaymentIdempotency.cancellation_refund("LF00000005"),
                order_no="LF00000005",
                type=PaymentTransactionType.REFUND,
                amount_cents=24_000,
                status=PaymentRequestStatus.ABANDONED,
                attempts=5,
                last_error="channel timeout",
            ),
        ],
        reservations=[
            ReservationSnapshot(
                id=4, equipment_id=3, requester_id=204, requester_name="孙同学",
                start_time=start_before_refund, end_time=start_before_refund + timedelta(hours=1),
                status=ReservationStatus.PAID,
            ),
            ReservationSnapshot(
                id=5, equipment_id=1, requester_id=205, requester_name="赵同学",
                start_time=now + timedelta(hours=4), end_time=now + timedelta(hours=6),
                status=ReservationStatus.REFUNDING,
            ),
        ],
    )

    findings = list(
        stream_reconciliation_findings(
            lazy_bill_lines(), ledger, settlement_date="2026-12-28", now=now
        )
    )
    by_order = {f.order_no: f for f in findings}

    assert by_order["LF00000001"].kind == ReconcileFindingKind.CALLBACK_LOST_CHANNEL_SUCCESS
    assert by_order["LF00000001"].is_discrepancy is True

    # FAILED 通知被正确忽略，绝不误报差账
    assert by_order["LF00000002"].kind == ReconcileFindingKind.NON_SUCCESS_IGNORED_OK
    assert by_order["LF00000002"].is_discrepancy is False

    assert by_order["LF00000003"].kind == ReconcileFindingKind.AMOUNT_MISMATCH
    assert by_order["LF00000003"].delta_cents == 2_000

    assert by_order["LF00000004"].kind == ReconcileFindingKind.LATE_REFUND_AFTER_START
    assert by_order["LF00000004"].is_discrepancy is False

    assert by_order["LF00000005"].kind == ReconcileFindingKind.STUCK_REFUNDING_OUTBOUND_EXHAUSTED
    assert by_order["LF00000005"].is_discrepancy is True
    assert by_order["LF00000005"].affects_user_quota is True
    assert by_order["LF00000005"].discrepancy_key == "outbound|LF00000005:REF:CANCEL"

    assert by_order["LF00000006"].kind == ReconcileFindingKind.STATUS_MISMATCH
    assert by_order["LF00000007"].kind == ReconcileFindingKind.MISSING_IN_CHANNEL

    # 铁律：财务对账差账绝不下线任何正常设备
    assert all(f.equipment_taken_offline is False for f in findings)


def test_iter_channel_bill_entries_is_true_generator() -> None:
    """确保第 1 级解析器是惰性生成器，且跳过注释/空行/CSV 表头."""
    gen = iter_channel_bill_entries(
        [
            "# comment",
            "   ",
            "channel_txn_id,order_no,type,amount_cents,status,occurred_at",
            "CH-10,LF00000010,PAYMENT,500,SUCCESS,2026-12-28T05:00:00Z",
        ]
    )
    first = next(gen)
    assert first.channel_txn_id == "CH-10"
    assert first.amount_cents == 500


def test_utc_settlement_excludes_previous_and_next_day_and_matches_boundary_refund():
    start = datetime(2026, 12, 28, tzinfo=UTC)
    end = start + timedelta(days=1)

    def tx(order, timestamp, kind=PaymentTransactionType.PAYMENT, amount=5000):
        return LocalTransactionRecord(
            order_no=order, idempotency_key=order + ':' + kind.value,
            type=kind, amount_cents=amount, channel_txn_id='CH-' + order + kind.value,
            status="SUCCESS", occurred_at=timestamp,
        )

    ledger = LedgerRecord(transactions=[
        tx("previous", start - timedelta(microseconds=1)),
        tx("next", end),
        tx("refund", start - timedelta(days=1)),
        tx("refund", start, PaymentTransactionType.REFUND, 5000),
    ])
    lines = [
        "CH-PREV,previous,REFUND,9000,SUCCESS,2026-12-27T23:59:59.999999Z",
        "CH-NEXT,next,PAYMENT,9000,SUCCESS,2026-12-29T00:00:00Z",
        # UTC midnight expressed as an offset timestamp.
        "CH-REF,refund,REFUND,5000,SUCCESS,2026-12-28T08:00:00+08:00",
    ]
    findings = list(stream_reconciliation_findings(
        lines, ledger, settlement_date="2026-12-28", now=end
    ))
    assert not findings
    prior_day_only = LedgerRecord(transactions=[tx("previous", start - timedelta(seconds=1))])
    assert not list(stream_reconciliation_findings(
        [], prior_day_only, settlement_date="2026-12-28", now=end
    ))
