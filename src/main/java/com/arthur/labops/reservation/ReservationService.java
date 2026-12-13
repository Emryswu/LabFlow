package com.arthur.labops.reservation;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.reservation.expiry.ReservationDeadlineEvent;
import com.arthur.labops.reservation.expiry.ReservationDeadlineKind;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.user.UserRole;

/**
 * 预约生命周期中由用户触发的步骤，每步一个事务：
 * 创建（PENDING）&rarr; 审批（APPROVED；收费设备为 AWAITING_PAYMENT；或 REJECTED）
 * &rarr; 取消或完成。
 *
 * <p>没人点击的步骤在别处：审批和付款截止在 {@code reservation.expiry}，付款回调在
 * {@code payment}，数据库兜底扫描在 {@code ReservationExpiryCompensationJob}。
 * {@link ReservationApplicationService} 用应用锁包住 {@link #create}。
 */
@Service
public class ReservationService {

    private final EquipmentRepository equipmentRepository;
    private final ReservationRepository reservationRepository;
    private final PlatformUserRepository userRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final Duration approvalTimeout;
    private final Duration maxDuration;
    private final Duration maxAdvance;
    private final int maxActivePerUser;
    private final Duration paymentWindow;
    private final ReservationPaymentGateway paymentGateway;
    private final ReservationClosureService closureService;
    private final CurrentUserService currentUserService;
    private final AuditLogService auditLogService;
    private final EquipmentStatusService equipmentStatusService;
    private final ReservationConflictHints conflictHints;

    public ReservationService(EquipmentRepository equipmentRepository,
                              ReservationRepository reservationRepository,
                              PlatformUserRepository userRepository,
                              ApplicationEventPublisher eventPublisher,
                              @Value("${labops.reservation-approval-timeout:15m}") Duration approvalTimeout,
                              @Value("${labops.reservation-max-duration:12h}") Duration maxDuration,
                              @Value("${labops.reservation-max-advance:30d}") Duration maxAdvance,
                              @Value("${labops.reservation-max-active-per-user:20}") int maxActivePerUser,
                              @Value("${labops.payment.window:10m}") Duration paymentWindow,
                              ReservationPaymentGateway paymentGateway,
                              ReservationClosureService closureService,
                              CurrentUserService currentUserService,
                              AuditLogService auditLogService,
                              EquipmentStatusService equipmentStatusService,
                              ReservationConflictHints conflictHints) {
        this.equipmentRepository = equipmentRepository;
        this.reservationRepository = reservationRepository;
        this.userRepository = userRepository;
        this.eventPublisher = eventPublisher;
        this.approvalTimeout = approvalTimeout;
        this.maxDuration = maxDuration;
        this.maxAdvance = maxAdvance;
        this.maxActivePerUser = maxActivePerUser;
        this.paymentWindow = paymentWindow;
        this.paymentGateway = paymentGateway;
        this.closureService = closureService;
        this.currentUserService = currentUserService;
        this.auditLogService = auditLogService;
        this.equipmentStatusService = equipmentStatusService;
        this.conflictHints = conflictHints;
    }

    // ---------------------------------------------------------------- 创建

    /**
     * 创建一个 PENDING 预约，并设置它的审批截止时间。
     *
     * <p>用户和设备的主键锁把配额和时段的修改串行化。在 RR 隔离级别下，一次结果为空的
     * 冲突扫描可能锁住预约表 PRIMARY 索引的 supremum 间隙，之后并发的插入意向锁即使
     * 落在不同设备上也可能死锁。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReservationResponse create(CreateReservationRequest request) {
        Instant now = Instant.now();
        ensureValidTimeWindow(request.startTime(), request.endTime(), now);

        PlatformUser requester = lockUserAndEnsureQuota(currentUserService.getRequiredUser());
        Equipment equipment = lockReservableEquipment(request.equipmentId());
        ensureNoConflict(equipment.getId(), request.startTime(), request.endTime(), null);

        Reservation saved = saveNewReservation(equipment, requester, request, now);
        auditLogService.record(requester, "RESERVATION_CREATED", "RESERVATION", saved.getId(),
                "预约设备 " + equipment.getCode());
        eventPublisher.publishEvent(ReservationDeadlineEvent.arm(
                ReservationDeadlineKind.APPROVAL, saved.getId(), saved.getExpiresAt()));
        return ReservationResponse.from(saved);
    }

    private void ensureValidTimeWindow(Instant start, Instant end, Instant now) {
        if (!start.isBefore(end)) {
            throw BusinessException.badRequest("INVALID_RESERVATION_TIME", "预约开始时间必须早于结束时间");
        }
        if (!start.isAfter(now)) {
            throw BusinessException.badRequest("RESERVATION_START_IN_PAST", "预约开始时间必须晚于当前时间");
        }
        if (start.isAfter(now.plus(maxAdvance))) {
            throw BusinessException.badRequest(
                    "RESERVATION_TOO_FAR_AHEAD", "预约开始时间不能超过 " + maxAdvance.toDays() + " 天后");
        }
        Duration duration = Duration.between(start, end);
        if (duration.compareTo(maxDuration) > 0) {
            throw BusinessException.badRequest(
                    "RESERVATION_DURATION_TOO_LONG", "单次预约时长不能超过 " + maxDuration.toHours() + " 小时");
        }
    }

    private PlatformUser lockUserAndEnsureQuota(PlatformUser requester) {
        lockUser(requester.getId());
        long active = reservationRepository.countByRequesterIdAndStatusIn(
                requester.getId(), ReservationStatuses.QUOTA);
        if (active >= maxActivePerUser) {
            throw BusinessException.conflict(
                    "RESERVATION_QUOTA_EXCEEDED", "未关闭预约数量已达上限（" + maxActivePerUser + "）");
        }
        return requester;
    }

    /** 给申请人加行锁，这样同一个用户的两个请求不会都通过配额检查。 */
    private void lockUser(Long userId) {
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> BusinessException.unauthorized(
                        "CURRENT_USER_NOT_FOUND", "当前登录用户不存在"));
    }

    private Equipment lockReservableEquipment(Long equipmentId) {
        Equipment equipment = equipmentRepository.findByIdForUpdate(equipmentId)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));
        ensureEquipmentReservable(equipment);
        return equipment;
    }

    private static void ensureEquipmentReservable(Equipment equipment) {
        if (equipment.getStatus() == EquipmentStatus.MAINTENANCE
                || equipment.getStatus() == EquipmentStatus.RETIRED) {
            throw BusinessException.conflict("EQUIPMENT_UNAVAILABLE", "设备当前不可预约");
        }
    }

    private Reservation saveNewReservation(Equipment equipment, PlatformUser requester,
                                           CreateReservationRequest request, Instant now) {
        Reservation reservation = new Reservation(
                equipment,
                requester.getId(),
                requester.getDisplayName(),
                request.purpose().trim(),
                request.startTime(),
                request.endTime(),
                now.plus(approvalTimeout));
        return reservationRepository.save(reservation);
    }

    // ---------------------------------------------------------------- 批准或驳回

    /**
     * 老师或管理员批准或驳回一个 PENDING 预约。批准时会在设备锁下重新检查时段，然后
     * 要么直接确认（免费设备），要么开出付款订单并设置付款截止时间。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ReservationAlreadyExpiredException.class)
    public ReservationResponse decide(Long reservationId, ReservationDecisionRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        ensureTeacherOrAdmin(actor);
        Reservation reservation = lockEquipmentAndReservation(reservationId);
        Instant now = Instant.now();
        ensurePendingAndUnexpired(reservation, now);

        applyDecision(reservation, request.decision(), now);
        auditLogService.record(actor, "RESERVATION_" + request.decision().name(),
                "RESERVATION", reservation.getId(), decisionDetail(reservation));
        // 无论批准还是驳回都已有结论，审批截止就作废了。直接撤掉，而不是让它一直挂到
        // 原定时间。
        eventPublisher.publishEvent(ReservationDeadlineEvent.disarm(
                ReservationDeadlineKind.APPROVAL, reservation.getId(), reservation.getExpiresAt()));
        return ReservationResponse.from(reservation);
    }

    /**
     * 发现预约已经过期时，当场把它置为过期并拒绝这次审批。{@code decide} 遇到这个
     * 异常不会回滚，所以过期状态会保留下来。
     */
    private void ensurePendingAndUnexpired(Reservation reservation, Instant now) {
        if (reservation.getStatus() != ReservationStatus.PENDING) {
            throw BusinessException.conflict("RESERVATION_NOT_PENDING", "只有待审批预约可以处理");
        }
        if (reservation.expireIfPending(now)) {
            auditLogService.recordSystem(
                    "RESERVATION_EXPIRED", "RESERVATION", reservation.getId(), "审批时发现待审批预约已过期");
            throw new ReservationAlreadyExpiredException();
        }
    }

    private void applyDecision(Reservation reservation, ReservationStatus decision, Instant now) {
        switch (decision) {
            case APPROVED -> {
                Equipment equipment = reservation.getEquipment();
                ensureEquipmentReservable(equipment);
                ensureNoConflict(
                        equipment.getId(),
                        reservation.getStartTime(),
                        reservation.getEndTime(),
                        reservation.getId());
                approveOrBill(reservation, equipment, now);
                equipmentStatusService.sync(equipment.getId());
            }
            case REJECTED -> reservation.reject();
            default -> throw BusinessException.badRequest(
                    "INVALID_RESERVATION_DECISION", "审批结果只能是 APPROVED 或 REJECTED");
        }
    }

    /**
     * 免费设备直接变成 APPROVED，和引入支付之前完全一样。收费设备停在 AWAITING_PAYMENT：
     * 它保留时段，但只保留一个付款窗口的时间，同时为这笔钱开出订单。
     */
    private void approveOrBill(Reservation reservation, Equipment equipment, Instant now) {
        long amountCents = ReservationPricing.amountCents(
                equipment.getHourlyPriceCents(), reservation.getStartTime(), reservation.getEndTime());
        if (amountCents <= 0) {
            reservation.approve();
            return;
        }
        Instant deadline = resolvePaymentDeadline(reservation, now);
        reservation.awaitPayment(deadline);
        paymentGateway.openOrder(reservation, amountCents);
        eventPublisher.publishEvent(ReservationDeadlineEvent.arm(
                ReservationDeadlineKind.PAYMENT, reservation.getId(), deadline));
    }

    private Instant resolvePaymentDeadline(Reservation reservation, Instant now) {
        if (!reservation.getStartTime().isAfter(now)) {
            // 时段已经开始的收费预约根本不能给付款窗口：任何窗口都会占用用户本该已经在用的
            // 时间，窗口关闭时还会在使用中途把时段收走。
            throw BusinessException.conflict(
                    "RESERVATION_START_ALREADY_PASSED", "预约开始时间已过，无法进入支付流程，请重新预约");
        }
        // 付款窗口绝不能比它占着的时段活得更久。两分钟后就开始的预约，不能给它十分钟去付款。
        Instant windowEnd = now.plus(paymentWindow);
        return windowEnd.isBefore(reservation.getStartTime())
                ? windowEnd
                : reservation.getStartTime();
    }

    private static String decisionDetail(Reservation reservation) {
        return reservation.getStatus() == ReservationStatus.AWAITING_PAYMENT
                ? "预约审批通过，等待支付"
                : "预约审批";
    }

    // ---------------------------------------------------------------- 取消与完成

    /**
     * 所有者（或管理员）取消。当前状态下取消意味着什么由 {@link ReservationClosureService}
     * 决定，包括为 PAID 预约发起退款。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReservationResponse cancel(Long reservationId) {
        PlatformUser actor = currentUserService.getRequiredUser();
        Reservation reservation = lockEquipmentAndReservation(reservationId);
        ensureCancellableBy(reservation, actor);

        Long equipmentId = reservation.getEquipment().getId();
        Instant now = Instant.now();
        ReservationClosure closure = closureService.close(reservation, now);
        if (closure == ReservationClosure.NOT_CLOSEABLE) {
            if (reservation.isConfirmedAndEnded(now)) {
                throw BusinessException.conflict("RESERVATION_SLOT_ENDED", "预约时段已结束，不能取消或退款");
            }
            throw BusinessException.conflict("RESERVATION_NOT_CANCELLABLE", "当前预约状态不能取消");
        }
        equipmentStatusService.sync(equipmentId);
        auditLogService.record(actor, "RESERVATION_CANCELLED", "RESERVATION", reservation.getId(),
                cancellationDetail(closure));
        return ReservationResponse.from(reservation);
    }

    private static void ensureCancellableBy(Reservation reservation, PlatformUser actor) {
        if (!reservation.getRequesterId().equals(actor.getId()) && actor.getRole() != UserRole.ADMIN) {
            throw BusinessException.forbidden("RESERVATION_NOT_OWNED", "只能取消自己的预约");
        }
        if (reservation.getStatus() == ReservationStatus.REFUNDING) {
            throw BusinessException.conflict("RESERVATION_REFUND_IN_PROGRESS", "退款处理中，无需重复取消");
        }
    }

    private static String cancellationDetail(ReservationClosure closure) {
        return closure == ReservationClosure.REFUND_PENDING
                ? "取消已支付预约，退款处理中"
                : "取消预约";
    }

    /**
     * 老师或管理员把已确认的预约标记为已使用。没人点完成的时段，结束后由补偿扫描完成。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReservationResponse complete(Long reservationId) {
        PlatformUser actor = currentUserService.getRequiredUser();
        ensureTeacherOrAdmin(actor);
        Reservation reservation = lockEquipmentAndReservation(reservationId);
        // APPROVED（免费）和 PAID（已付款）是两种已确认形态。
        if (!ReservationStatuses.CONFIRMED.contains(reservation.getStatus())) {
            throw BusinessException.conflict("RESERVATION_NOT_COMPLETABLE", "只有已批准或已支付预约可以完成");
        }
        Long equipmentId = reservation.getEquipment().getId();
        reservation.complete();
        equipmentStatusService.sync(equipmentId);
        auditLogService.record(actor, "RESERVATION_COMPLETED", "RESERVATION", reservation.getId(), "确认设备使用完成");
        return ReservationResponse.from(reservation);
    }

    // ---------------------------------------------------------------- 列表

    @Transactional(readOnly = true)
    public Page<ReservationResponse> findAll(ReservationStatus status, Long equipmentId,
                                             Instant from, Instant to, Pageable pageable) {
        PlatformUser actor = currentUserService.getRequiredUser();
        if (from != null && to != null && !from.isBefore(to)) {
            throw BusinessException.badRequest("INVALID_TIME_WINDOW", "开始时间必须早于结束时间");
        }
        Page<Reservation> page = reservationRepository.findAll(
                ReservationSpecifications.search(status, equipmentId, from, to, actor), pageable);
        Map<Long, List<ReservationConflict>> conflicts = conflictHints.forPage(page.getContent(), actor);
        return page.map(reservation -> ReservationResponse.from(
                reservation, conflicts.getOrDefault(reservation.getId(), List.of())));
    }

    // ---------------------------------------------------------------- 以上各步共用

    /**
     * 预约状态变更和创建工单都会碰同一批设备行和预约行。总是先拿设备行、再拿预约行，
     * 这样并发的批准、取消、完成和故障报修就不会形成 Equipment <-> Reservation 的死锁环。
     */
    private Reservation lockEquipmentAndReservation(Long reservationId) {
        Long equipmentId = reservationRepository.findEquipmentIdById(reservationId)
                .orElseThrow(() -> BusinessException.notFound("RESERVATION_NOT_FOUND", "预约不存在"));

        equipmentRepository.findByIdForUpdate(equipmentId)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));

        return reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> BusinessException.notFound("RESERVATION_NOT_FOUND", "预约不存在"));
    }

    private static void ensureTeacherOrAdmin(PlatformUser actor) {
        if (actor.getRole() != UserRole.TEACHER && actor.getRole() != UserRole.ADMIN) {
            throw BusinessException.forbidden("RESERVATION_DECISION_FORBIDDEN", "当前角色无权审批或完成预约");
        }
    }

    /**
     * 调用方持有设备主键锁，所以在本事务完成之前，其他写时段的操作没法插入冲突的预约。
     * 保留当前读；READ_COMMITTED 避免 RR 在冲突范围上加间隙锁，包括范围内一条预约都
     * 没有的情况。
     */
    private void ensureNoConflict(Long equipmentId, Instant start, Instant end, Long excludeId) {
        if (!reservationRepository.findConflictsForUpdate(
                equipmentId, ReservationStatuses.OCCUPIED, end, start, excludeId).isEmpty()) {
            throw BusinessException.conflict("RESERVATION_CONFLICT", "该设备在所选时间段已有预约");
        }
    }
}
