"""LabFlow 纯函数领域规则引擎.

严格遵守 LabFlow 核心不变量：
1. 所有涉及当前时间的函数显式接收 `now: datetime`，绝不在内部调用隐式 `datetime.now()`；
2. 预约配额状态 vs 占时段状态严格隔离（REFUNDING 计配额但不占时段，PENDING 允许重叠）；
3. 半开区间 `[start, end)` 冲突判定（首尾相接不算冲突）；
4. 亚秒级向上取整到每开始一分钟、再向上取整到分，杜绝 59s / 500ms 短预约被截断为 0 元；
5. 支付窗口 `min(now + payment_window, start_time)` 绝不越过预约开始时间；
6. 学生视角自动隐藏他人预约占用人真实姓名。
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

from labflow_ai_copilot.schemas import (
    ActorContext,
    EquipmentSnapshot,
    EquipmentStatus,
    FaultSeverity,
    ImpactedReservationItem,
    PaymentOrderSnapshot,
    ReservationConflictView,
    ReservationSnapshot,
    ReservationStatus,
    SlotRecommendation,
    UserRole,
    WorkOrderPriority,
)

# 1:1 对齐 com.arthur.labops.reservation.ReservationStatuses
QUOTA_STATUSES: frozenset[ReservationStatus] = frozenset(
    {
        ReservationStatus.PENDING,
        ReservationStatus.APPROVED,
        ReservationStatus.AWAITING_PAYMENT,
        ReservationStatus.PAID,
        ReservationStatus.REFUNDING,
    }
)

OCCUPIED_STATUSES: frozenset[ReservationStatus] = frozenset(
    {
        ReservationStatus.APPROVED,
        ReservationStatus.AWAITING_PAYMENT,
        ReservationStatus.PAID,
    }
)

CONFIRMED_STATUSES: frozenset[ReservationStatus] = frozenset(
    {
        ReservationStatus.APPROVED,
        ReservationStatus.PAID,
    }
)

OPEN_STATUSES: frozenset[ReservationStatus] = QUOTA_STATUSES

DEFAULT_MAX_ACTIVE_PER_USER: int = 20
DEFAULT_PAYMENT_WINDOW: timedelta = timedelta(minutes=10)
DEFAULT_MAX_DURATION: timedelta = timedelta(hours=12)
DEFAULT_MAX_ADVANCE: timedelta = timedelta(days=30)
OUTBOUND_DISCREPANCY_KEY_PREFIX: str = "outbound|"


class DomainRuleViolation(ValueError):
    """结构化领域规则冲突异常（对齐 LabFlow BusinessException）."""

    def __init__(self, code: str, message: str, http_status: int = 409) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.http_status = http_status


def ensure_utc(dt: datetime) -> datetime:
    """将时间统一为带时区的 UTC datetime（无时区输入默认按 UTC 解释）."""
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def order_no_for(reservation_id: int) -> str:
    """对齐 PaymentService.orderNoFor(Long reservationId)."""
    return f"LF{reservation_id:08d}"


class PaymentIdempotency:
    """1:1 对齐 com.arthur.labops.payment.PaymentIdempotency."""

    @staticmethod
    def payment(order_no: str) -> str:
        return f"{order_no}:PAY"

    @staticmethod
    def cancellation_refund(order_no: str) -> str:
        return f"{order_no}:REF:CANCEL"

    @staticmethod
    def late_payment_refund(order_no: str) -> str:
        return f"{order_no}:REF:LATE"

    @staticmethod
    def describe_intent(idempotency_key: str) -> str:
        """解析幂等键（兼容渠道尝试后缀 `#n`）对应的业务意图."""
        base_key = idempotency_key.split("#", 1)[0]
        if base_key.endswith(":PAY"):
            return "订单全额扣款意图 (:PAY)"
        if base_key.endswith(":REF:CANCEL"):
            return "已支付预约取消触发的全额退款意图 (:REF:CANCEL)"
        if base_key.endswith(":REF:LATE"):
            return "支付窗口关闭后晚到款项的自动补偿退款意图 (:REF:LATE)"
        return f"自定义幂等意图 ({base_key})"


def intervals_overlap(
    start_a: datetime,
    end_a: datetime,
    start_b: datetime,
    end_b: datetime,
) -> bool:
    """半开区间 `[start_a, end_a)` 与 `[start_b, end_b)` 重叠判定（首尾相接不算冲突）."""
    sa, ea = ensure_utc(start_a), ensure_utc(end_a)
    sb, eb = ensure_utc(start_b), ensure_utc(end_b)
    return sa < eb and sb < ea


def started_minutes_between(start_time: datetime, end_time: datetime) -> int:
    """从亚秒级（微秒）开始向上取整到「已开始的分钟数」.

    对齐 ReservationService.amountCentsFor：
    - 500ms -> started_seconds=1 -> started_minutes=1
    - 59s -> started_seconds=59 -> started_minutes=1
    - 60s -> started_seconds=60 -> started_minutes=1
    - 60s + 1ms -> started_seconds=61 -> started_minutes=2
    """
    st, et = ensure_utc(start_time), ensure_utc(end_time)
    if et <= st:
        raise DomainRuleViolation(
            "INVALID_RESERVATION_DURATION",
            "预约结束时间必须晚于开始时间",
            http_status=400,
        )
    delta = et - st
    whole_seconds = delta.days * 86_400 + delta.seconds
    started_seconds = whole_seconds + 1 if delta.microseconds > 0 else whole_seconds
    return (started_seconds + 59) // 60


def calculate_amount_cents(
    start_time: datetime,
    end_time: datetime,
    hourly_price_cents: int,
) -> int:
    """按小时定价、按开始的每一分钟计费并向上取整到分（纯整数运算无浮点误差）."""
    if hourly_price_cents < 0:
        raise DomainRuleViolation(
            "INVALID_HOURLY_PRICE",
            "设备小时单价不能为负数",
            http_status=400,
        )
    if hourly_price_cents == 0:
        return 0
    started_minutes = started_minutes_between(start_time, end_time)
    return (hourly_price_cents * started_minutes + 59) // 60


def resolve_payment_deadline(
    start_time: datetime,
    now: datetime,
    payment_window: timedelta = DEFAULT_PAYMENT_WINDOW,
) -> datetime:
    """计算计价预约批准后的支付窗口截止时间：`min(now + payment_window, start_time)`.

    对齐 ReservationService.resolvePaymentDeadline：绝不越过预约开始时间。
    """
    st = ensure_utc(start_time)
    current = ensure_utc(now)
    if st <= current:
        raise DomainRuleViolation(
            "RESERVATION_START_ALREADY_PASSED",
            "预约开始时间已过，无法进入支付流程，请重新预约",
            http_status=409,
        )
    window_end = current + payment_window
    return window_end if window_end < st else st


def should_cancel_paid_reservation_on_full_refund(
    start_time: datetime,
    now: datetime,
) -> bool:
    """全额退款回调是否应联动将 PAID 预约置为 CANCELLED 并释放时段.

    对齐 Reservation.cancelOnFullRefundIfNotStarted(now)：
    仅当处理回调时刻严格早于预约 start_time 才取消；已开始（含恰好 start_time）只记退款不改状态与版本号。
    """
    return ensure_utc(now) < ensure_utc(start_time)


def mask_requester_name_for_viewer(
    requester_id: int,
    requester_name: str,
    viewer: ActorContext,
) -> str | None:
    """对齐 README / ReservationConflict：学生看不到其他人的预约占用人姓名."""
    if viewer.role == UserRole.STUDENT and requester_id != viewer.user_id:
        return None
    return requester_name


def count_user_quota(reservations: list[ReservationSnapshot], user_id: int) -> int:
    """统计指定用户当前占用配额的未关闭预约数（含 REFUNDING）."""
    return sum(
        1
        for r in reservations
        if r.requester_id == user_id and r.status in QUOTA_STATUSES
    )


def find_conflicts(
    candidate_start: datetime,
    candidate_end: datetime,
    reservations: list[ReservationSnapshot],
    viewer: ActorContext,
    exclude_reservation_id: int | None = None,
) -> list[ReservationConflictView]:
    """查找与半开区间 `[candidate_start, candidate_end)` 冲突且真正占时段的预约.

    注意：只有 APPROVED / AWAITING_PAYMENT / PAID 占用设备日历；
    REFUNDING 与 PENDING 绝不阻塞日历时段！
    """
    conflicts: list[ReservationConflictView] = []
    for res in reservations:
        if exclude_reservation_id is not None and res.id == exclude_reservation_id:
            continue
        if res.status not in OCCUPIED_STATUSES:
            continue
        if intervals_overlap(candidate_start, candidate_end, res.start_time, res.end_time):
            conflicts.append(
                ReservationConflictView(
                    id=res.id,
                    start_time=ensure_utc(res.start_time),
                    end_time=ensure_utc(res.end_time),
                    status=res.status,
                    requester_name=mask_requester_name_for_viewer(
                        res.requester_id, res.requester_name, viewer
                    ),
                )
            )
    conflicts.sort(key=lambda c: (c.start_time, c.id))
    return conflicts


def recommend_free_slots(
    equipment: EquipmentSnapshot,
    reservations: list[ReservationSnapshot],
    window_start: datetime,
    window_end: datetime,
    duration: timedelta,
    now: datetime,
    viewer: ActorContext,
    max_slots: int = 5,
    step_minutes: int = 30,
    payment_window: timedelta = DEFAULT_PAYMENT_WINDOW,
) -> list[SlotRecommendation]:
    """在指定时间窗内搜寻无冲突的半开区间候选槽位，并给出精确费用与支付窗口提示."""
    if equipment.status in (EquipmentStatus.MAINTENANCE, EquipmentStatus.RETIRED):
        return []
    if duration <= timedelta(0) or duration > DEFAULT_MAX_DURATION:
        raise DomainRuleViolation(
            "INVALID_RESERVATION_DURATION",
            f"单次预约时长必须大于 0 且不超过 {int(DEFAULT_MAX_DURATION.total_seconds() // 3600)} 小时",
            http_status=400,
        )

    current = ensure_utc(now)
    max_allowed_start = current + DEFAULT_MAX_ADVANCE
    search_start = max(ensure_utc(window_start), current + timedelta(minutes=1))
    search_end = min(ensure_utc(window_end), max_allowed_start + duration)
    step = timedelta(minutes=step_minutes)

    # 先按开始时间对齐到最近的分钟整点，便于展示可读候选槽
    if search_start.second or search_start.microsecond:
        search_start = search_start.replace(second=0, microsecond=0) + timedelta(minutes=1)

    recommendations: list[SlotRecommendation] = []
    cursor = search_start
    while cursor + duration <= search_end and len(recommendations) < max_slots:
        if cursor > max_allowed_start:
            break
        candidate_end = cursor + duration
        conflicts = find_conflicts(cursor, candidate_end, reservations, viewer)
        if not conflicts:
            billed_minutes = started_minutes_between(cursor, candidate_end)
            amount_cents = calculate_amount_cents(
                cursor, candidate_end, equipment.hourly_price_cents
            )
            is_free = amount_cents == 0
            deadline = None
            if is_free:
                payment_note = "免费设备：教师/管理员审批通过后直接进入 APPROVED。"
            else:
                deadline = resolve_payment_deadline(cursor, current, payment_window)
                clamped = deadline == cursor
                payment_note = (
                    "计价设备：审批后进入 AWAITING_PAYMENT，支付窗口受 start_time 夹紧（绝不越过预约开始时间）。"
                    if clamped
                    else f"计价设备：审批后进入 AWAITING_PAYMENT，支付窗口为 min(now+{int(payment_window.total_seconds() // 60)}m, start_time)。"
                )
            recommendations.append(
                SlotRecommendation(
                    start_time=cursor,
                    end_time=candidate_end,
                    billed_minutes=billed_minutes,
                    estimated_amount_cents=amount_cents,
                    is_free=is_free,
                    payment_window_deadline_if_approved_now=deadline,
                    payment_window_note=payment_note,
                )
            )
            cursor = candidate_end  # 给出不重叠的多样化时段候选
        else:
            # 跳到冲突预约结束点或按步长推进
            next_end = max(c.end_time for c in conflicts)
            cursor = max(cursor + step, next_end)
    return recommendations


def classify_fault_description(
    title: str, description: str
) -> tuple[FaultSeverity, WorkOrderPriority, list[str], list[str]]:
    """根据故障报修标题与描述进行分级分诊、定位疑似部件与生成安全处置检查单."""
    text = f"{title} {description}".lower()

    critical_keywords = ("冒烟", "起火", "漏电", "高压击穿", "真空失压", "辐射", "爆炸", "短路", "过热报警", "激光泄漏")
    high_keywords = ("限位", "回零", "温控", "波动", "无法启动", "泵", "压力异常", "报错", "死机", "卡死", "通讯中断", "失灵")

    if any(kw in text for kw in critical_keywords):
        severity = FaultSeverity.CRITICAL
        priority = WorkOrderPriority.URGENT
    elif any(kw in text for kw in high_keywords):
        severity = FaultSeverity.HIGH
        priority = WorkOrderPriority.HIGH
    else:
        severity = FaultSeverity.NORMAL
        priority = WorkOrderPriority.MEDIUM

    component_rules: list[tuple[tuple[str, ...], str]] = [
        (("样品台", "回零", "限位", "步进", "马达", "电机"), "精密运动样品台与限位传感器"),
        (("热盖", "温控", "温度", "制冷", "加热", "过热"), "温控加热/制冷模块与热电偶"),
        (("氘灯", "光源", "激光", "光路", "基线", "吸光度"), "光学光源（氘灯/激光器）与检测光路"),
        (("真空", "分子泵", "机械泵", "高压", "电子枪"), "真空系统/高压发生器"),
        (("泵", "色谱柱", "进样", "压力", "漏液", "管路"), "液路高压泵与进样管路密封件"),
        (("离心", "转子", "门锁", "震动", "不平衡"), "高速离心转子与安全门锁机构"),
    ]
    components = [
        label for keywords, label in component_rules if any(kw in text for kw in keywords)
    ]
    if not components:
        components = ["主机控制系统与通用传感器模块"]

    checklist: list[str] = [
        "核验设备现场电源、急停开关与安全联锁状态，确保操作人员无安全风险。",
        "记录报错代码、发生前实验参数与最近一次校准日志，禁止带故障强行复测。",
    ]
    if severity == FaultSeverity.CRITICAL:
        checklist.insert(0, "【紧急】立即切断主电源/高压/气源，疏散无关人员并张贴暂停使用警示牌。")
    if any(kw in text for kw in ("真空", "高压", "激光", "辐射")):
        checklist.append("联系设备负责人确认安全泄压/防护联锁状态后再开盖排查。")
    else:
        checklist.append("按 LabFlow 锁顺序（Equipment -> Reservation -> PaymentOrder）确认下线及退款影响后再执行维护。")

    return severity, priority, components, checklist


def assess_fault_impact(
    equipment: EquipmentSnapshot,
    reservations: list[ReservationSnapshot],
    payment_orders: list[PaymentOrderSnapshot],
    actor: ActorContext,
    now: datetime,
) -> tuple[
    bool,
    list[ImpactedReservationItem],
    list[ImpactedReservationItem],
    list[ImpactedReservationItem],
    int,
]:
    """评估故障报修下线对未来/未结束预约与退款的冲击波.

    严格对齐 WorkOrderService：
    - 仅 ADMIN / TEACHER 报修（或管理员派单/维修员接单）会将设备置为 MAINTENANCE 并取消全部开放预约；
      STUDENT 报修仅取消本人开放预约，不将设备下线。
    - 精准区分：
      1. 真正占时段需要联动取消的预约（APPROVED / AWAITING_PAYMENT / PAID）；
      2. 尚未占时段的待审批预约（PENDING）；
      3. 已在 REFUNDING 的预约（不占时段，已处于退款等待中，绝不重复触发退款！）。
    """
    current = ensure_utc(now)
    will_take_offline = actor.role in (UserRole.ADMIN, UserRole.TEACHER, UserRole.TECHNICIAN)
    order_by_res_id = {order.reservation_id: order for order in payment_orders}

    occupied_to_cancel: list[ImpactedReservationItem] = []
    pending_affected: list[ImpactedReservationItem] = []
    refunding_untouched: list[ImpactedReservationItem] = []
    total_refund_cents = 0

    for res in sorted(reservations, key=lambda item: (ensure_utc(item.start_time), item.id)):
        if res.equipment_id != equipment.id:
            continue
        if res.status not in OPEN_STATUSES:
            continue
        if ensure_utc(res.end_time) <= current and res.status != ReservationStatus.REFUNDING:
            continue

        masked_name = mask_requester_name_for_viewer(
            res.requester_id, res.requester_name, actor
        )
        can_cancel_this = will_take_offline or (res.requester_id == actor.user_id)

        if res.status == ReservationStatus.REFUNDING:
            refunding_untouched.append(
                ImpactedReservationItem(
                    reservation_id=res.id,
                    status=res.status,
                    start_time=ensure_utc(res.start_time),
                    end_time=ensure_utc(res.end_time),
                    requester_name=masked_name,
                    holds_calendar_slot=False,
                    will_be_cancelled=False,
                    estimated_refund_cents=0,
                    note="预约已处于 REFUNDING（不占设备时段，退款在途，无需重复触发取消或退款）",
                )
            )
            continue

        if res.status in OCCUPIED_STATUSES:
            refund_cents = 0
            if res.status == ReservationStatus.PAID:
                order = order_by_res_id.get(res.id)
                if order is not None:
                    refund_cents = order.refundable_cents
                else:
                    refund_cents = calculate_amount_cents(
                        res.start_time, res.end_time, equipment.hourly_price_cents
                    )
            if can_cancel_this:
                total_refund_cents += refund_cents
            note = (
                f"占时段预约将联动取消并触发原路全额退款 {refund_cents} 分（幂等键 {order_no_for(res.id)}:REF:CANCEL）"
                if (can_cancel_this and refund_cents > 0)
                else (
                    "占时段预约将联动取消并释放日历时段（无实付退款）"
                    if can_cancel_this
                    else "学生报修无权下线设备，不影响他人占时段预约（需待管理员派单或维修员接单后联动取消）"
                )
            )
            occupied_to_cancel.append(
                ImpactedReservationItem(
                    reservation_id=res.id,
                    status=res.status,
                    start_time=ensure_utc(res.start_time),
                    end_time=ensure_utc(res.end_time),
                    requester_name=masked_name,
                    holds_calendar_slot=True,
                    will_be_cancelled=can_cancel_this,
                    estimated_refund_cents=refund_cents if can_cancel_this else 0,
                    note=note,
                )
            )
        elif res.status == ReservationStatus.PENDING:
            pending_affected.append(
                ImpactedReservationItem(
                    reservation_id=res.id,
                    status=res.status,
                    start_time=ensure_utc(res.start_time),
                    end_time=ensure_utc(res.end_time),
                    requester_name=masked_name,
                    holds_calendar_slot=False,
                    will_be_cancelled=can_cancel_this,
                    estimated_refund_cents=0,
                    note=(
                        "待审批预约（未占时段）将一并关闭，避免维护期间被误批"
                        if can_cancel_this
                        else "他人待审批预约暂不受学生报修影响"
                    ),
                )
            )

    return (
        will_take_offline,
        occupied_to_cancel,
        pending_affected,
        refunding_untouched,
        total_refund_cents,
    )
