"""LabFlow 纯函数领域规则引擎测试（显式传 now，确定性重放）."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

import pytest

from labflow_ai_copilot.domain import (
    DomainRuleViolation,
    PaymentIdempotency,
    assess_fault_impact,
    calculate_amount_cents,
    count_user_quota,
    find_conflicts,
    intervals_overlap,
    recommend_free_slots,
    resolve_payment_deadline,
    should_cancel_paid_reservation_on_full_refund,
    started_minutes_between,
)
from labflow_ai_copilot.schemas import (
    ActorContext,
    EquipmentSnapshot,
    EquipmentStatus,
    PaymentOrderSnapshot,
    PaymentOrderStatus,
    ReservationSnapshot,
    ReservationStatus,
    UserRole,
)

UTC = timezone.utc


def _actor(role: UserRole, user_id: int = 10) -> ActorContext:
    return ActorContext(
        user_id=user_id,
        username=role.value.lower(),
        display_name=f"{role.value}用户",
        role=role,
    )


def test_subsecond_billing_prevents_zero_cent_truncation() -> None:
    """对齐 ReservationService.amountCentsFor：500ms/59s/60s/60s+1ms 绝不被截断成 0 元."""
    base = datetime(2026, 12, 30, 9, 0, 0, tzinfo=UTC)

    # 500ms 短预约（12000 分/小时 = 200 分/分钟）-> 必须按 1 分钟计 200 分，不能掉进免费路径！
    assert started_minutes_between(base, base + timedelta(milliseconds=500)) == 1
    assert calculate_amount_cents(base, base + timedelta(milliseconds=500), 12_000) == 200

    # 59 秒 -> 1 分钟 -> 200 分
    assert calculate_amount_cents(base, base + timedelta(seconds=59), 12_000) == 200

    # 恰好 60 秒 -> 1 分钟 -> 200 分
    assert calculate_amount_cents(base, base + timedelta(seconds=60), 12_000) == 200

    # 60 秒 + 1 毫秒 -> 进入第 2 分钟 -> 400 分
    assert started_minutes_between(base, base + timedelta(seconds=60, milliseconds=1)) == 2
    assert calculate_amount_cents(base, base + timedelta(seconds=60, milliseconds=1), 12_000) == 400

    # 低单价 100 分/小时，1 分钟 = 100/60 = 1.666 分 -> 向上取整 2 分
    assert calculate_amount_cents(base, base + timedelta(milliseconds=10), 100) == 2

    # 免费设备恒为 0 分
    assert calculate_amount_cents(base, base + timedelta(hours=3), 0) == 0


def test_payment_window_clamped_to_start_time() -> None:
    """支付窗口遵循 min(now + 10m, start_time)，绝不越过 start_time."""
    now = datetime(2026, 12, 30, 8, 50, 0, tzinfo=UTC)

    # 距离开始 30 分钟 -> 拿满 10 分钟窗口
    start_far = now + timedelta(minutes=30)
    assert resolve_payment_deadline(start_far, now) == now + timedelta(minutes=10)

    # 距离开始仅 2 分钟 -> 被夹紧到 start_time，不能拿到 10 分钟
    start_near = now + timedelta(minutes=2)
    assert resolve_payment_deadline(start_near, now) == start_near

    # 已开始（含恰好等于 now）-> 抛出 RESERVATION_START_ALREADY_PASSED
    with pytest.raises(DomainRuleViolation) as exc_info:
        resolve_payment_deadline(now, now)
    assert exc_info.value.code == "RESERVATION_START_ALREADY_PASSED"


def test_full_refund_cancellation_boundary_at_start_time() -> None:
    """仅当 now < start_time 才取消 PAID 预约；恰好 start_time 或之后只记退款."""
    start = datetime(2026, 12, 30, 10, 0, 0, tzinfo=UTC)
    assert should_cancel_paid_reservation_on_full_refund(start, start - timedelta(seconds=1)) is True
    assert should_cancel_paid_reservation_on_full_refund(start, start) is False
    assert should_cancel_paid_reservation_on_full_refund(start, start + timedelta(minutes=5)) is False


def test_half_open_conflicts_refunding_not_occupying_and_student_masking() -> None:
    """验证半开区间首尾相接不冲突、REFUNDING/PENDING 不占时段、学生视角隐藏他人姓名."""
    day = datetime(2026, 12, 30, 0, 0, 0, tzinfo=UTC)
    # 首尾相接 [08:00, 10:00) vs [10:00, 12:00) 不冲突
    assert intervals_overlap(day + timedelta(hours=8), day + timedelta(hours=10),
                             day + timedelta(hours=10), day + timedelta(hours=12)) is False
    assert intervals_overlap(day + timedelta(hours=8), day + timedelta(hours=10, seconds=1),
                             day + timedelta(hours=10), day + timedelta(hours=12)) is True

    reservations = [
        ReservationSnapshot(
            id=1, equipment_id=1, requester_id=201, requester_name="周教授",
            start_time=day + timedelta(hours=10), end_time=day + timedelta(hours=12),
            status=ReservationStatus.PAID,
        ),
        ReservationSnapshot(
            id=2, equipment_id=1, requester_id=202, requester_name="王同学",
            start_time=day + timedelta(hours=12), end_time=day + timedelta(hours=14),
            status=ReservationStatus.REFUNDING,  # 绝不占时段！
        ),
        ReservationSnapshot(
            id=3, equipment_id=1, requester_id=203, requester_name="陈同学",
            start_time=day + timedelta(hours=12), end_time=day + timedelta(hours=14),
            status=ReservationStatus.PENDING,  # 允许重叠，不占时段！
        ),
        ReservationSnapshot(
            id=4, equipment_id=1, requester_id=204, requester_name="李同学",
            start_time=day + timedelta(hours=14), end_time=day + timedelta(hours=16),
            status=ReservationStatus.AWAITING_PAYMENT,  # 占时段！
        ),
    ]

    student_viewer = _actor(UserRole.STUDENT, user_id=999)
    teacher_viewer = _actor(UserRole.TEACHER, user_id=888)

    # [12:00, 14:00) 与 10:00-12:00 首尾相接，且同段只有 REFUNDING 与 PENDING -> 0 冲突！
    assert find_conflicts(
        day + timedelta(hours=12), day + timedelta(hours=14), reservations, viewer=student_viewer
    ) == []

    # [10:30, 15:00) 与 #1 (PAID) 和 #4 (AWAITING_PAYMENT) 冲突
    student_conflicts = find_conflicts(
        day + timedelta(hours=10, minutes=30), day + timedelta(hours=15),
        reservations, viewer=student_viewer,
    )
    assert [c.id for c in student_conflicts] == [1, 4]
    # 学生看不到他人占用人姓名
    assert all(c.requester_name is None for c in student_conflicts)

    # 教师可以看到占用人姓名
    teacher_conflicts = find_conflicts(
        day + timedelta(hours=10, minutes=30), day + timedelta(hours=15),
        reservations, viewer=teacher_viewer,
    )
    assert [c.requester_name for c in teacher_conflicts] == ["周教授", "李同学"]

    # 配额检查：REFUNDING 虽不占时段，但必须计入用户未关闭配额！
    assert count_user_quota(reservations, user_id=202) == 1


def test_fault_impact_distinguishes_occupied_pending_refunding_and_roles() -> None:
    """报修冲击评估需精确区分 OCCUPIED/PENDING/REFUNDING 并按角色决定是否下线."""
    now = datetime(2026, 12, 29, 8, 0, 0, tzinfo=UTC)
    day = datetime(2026, 12, 30, 0, 0, 0, tzinfo=UTC)
    eq = EquipmentSnapshot(
        id=1, code="SEM-201", name="扫描电镜", hourly_price_cents=12_000, status=EquipmentStatus.AVAILABLE
    )
    reservations = [
        ReservationSnapshot(
            id=101, equipment_id=1, requester_id=201, requester_name="林同学",
            start_time=day + timedelta(hours=9), end_time=day + timedelta(hours=11),
            status=ReservationStatus.PAID,
        ),
        ReservationSnapshot(
            id=102, equipment_id=1, requester_id=202, requester_name="周教授",
            start_time=day + timedelta(hours=13), end_time=day + timedelta(hours=14),
            status=ReservationStatus.AWAITING_PAYMENT,
        ),
        ReservationSnapshot(
            id=103, equipment_id=1, requester_id=203, requester_name="陈同学",
            start_time=day + timedelta(hours=10), end_time=day + timedelta(hours=12),
            status=ReservationStatus.PENDING,
        ),
        ReservationSnapshot(
            id=104, equipment_id=1, requester_id=204, requester_name="赵同学",
            start_time=day + timedelta(hours=11), end_time=day + timedelta(hours=13),
            status=ReservationStatus.REFUNDING,
        ),
    ]
    orders = [
        PaymentOrderSnapshot(
            order_no="LF00000101", reservation_id=101, equipment_id=1, payer_id=201,
            amount_cents=24_000, paid_cents=24_000, refunded_cents=0, status=PaymentOrderStatus.PAID,
        ),
    ]

    # 管理员报修 -> 下线设备，取消 #101(退24000分)、#102(退0分)、#103(PENDING)，不动 #104(REFUNDING)
    offline, occupied, pending, refunding, total_refund = assess_fault_impact(
        eq, reservations, orders, _actor(UserRole.ADMIN, 1), now=now
    )
    assert offline is True
    assert [i.reservation_id for i in occupied] == [101, 102]
    assert [i.reservation_id for i in pending] == [103]
    assert [i.reservation_id for i in refunding] == [104]
    assert refunding[0].holds_calendar_slot is False
    assert total_refund == 24_000

    # 学生本人(201)报修 -> 不下线设备，仅取消本人 #101，且他人姓名被隐藏
    offline_stu, occupied_stu, _, _, total_refund_stu = assess_fault_impact(
        eq, reservations, orders, _actor(UserRole.STUDENT, 201), now=now
    )
    assert offline_stu is False
    assert total_refund_stu == 24_000
    other_item = next(i for i in occupied_stu if i.reservation_id == 102)
    assert other_item.will_be_cancelled is False
    assert other_item.requester_name is None


def test_recommend_free_slots_and_idempotency_keys() -> None:
    """无冲突候选槽位推荐与幂等键语义解析."""
    now = datetime(2026, 12, 29, 8, 0, 0, tzinfo=UTC)
    day = datetime(2026, 12, 30, 0, 0, 0, tzinfo=UTC)
    eq = EquipmentSnapshot(
        id=1, code="SEM-201", name="扫描电镜", hourly_price_cents=12_000
    )
    occupied = [
        ReservationSnapshot(
            id=101, equipment_id=1, requester_id=201, requester_name="林同学",
            start_time=day + timedelta(hours=9), end_time=day + timedelta(hours=11),
            status=ReservationStatus.PAID,
        )
    ]
    slots = recommend_free_slots(
        equipment=eq,
        reservations=occupied,
        window_start=day + timedelta(hours=9),
        window_end=day + timedelta(hours=16),
        duration=timedelta(hours=1),
        now=now,
        viewer=_actor(UserRole.STUDENT, 999),
        max_slots=3,
    )
    assert len(slots) == 3
    # 第一个可用槽紧接 11:00 开始（半开区间首尾相接无冲突！）
    assert slots[0].start_time == day + timedelta(hours=11)
    assert slots[0].estimated_amount_cents == 12_000
    assert slots[0].payment_window_deadline_if_approved_now == now + timedelta(minutes=10)

    assert PaymentIdempotency.payment("LF00000101") == "LF00000101:PAY"
    assert PaymentIdempotency.cancellation_refund("LF00000101") == "LF00000101:REF:CANCEL"
    assert PaymentIdempotency.late_payment_refund("LF00000101") == "LF00000101:REF:LATE"
    assert "取消" in PaymentIdempotency.describe_intent("LF00000101:REF:CANCEL#2")
