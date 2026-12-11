package com.arthur.labops.reservation;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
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

@Service
public class ReservationService {

    /** @see ReservationStatuses#QUOTA */
    private static final Set<ReservationStatus> QUOTA_STATUSES = ReservationStatuses.QUOTA;

    /** @see ReservationStatuses#OCCUPIED */
    private static final Set<ReservationStatus> OCCUPIED_STATUSES = ReservationStatuses.OCCUPIED;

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
                              EquipmentStatusService equipmentStatusService) {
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
    }

    // User and equipment PK locks serialize quota and slot mutations. Under RR,
    // an empty conflict scan can lock the reservation PRIMARY supremum gap;
    // concurrent insert intentions can then deadlock even on different equipment.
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
        // Decided either way, so the approval deadline is spent. Drop it rather
        // than leaving it parked until its original instant.
        eventPublisher.publishEvent(ReservationDeadlineEvent.disarm(
                ReservationDeadlineKind.APPROVAL, reservation.getId(), reservation.getExpiresAt()));
        return ReservationResponse.from(reservation);
    }

    private PlatformUser lockUserAndEnsureQuota(PlatformUser requester) {
        lockUser(requester.getId());
        long active = reservationRepository.countByRequesterIdAndStatusIn(
                requester.getId(), QUOTA_STATUSES);
        if (active >= maxActivePerUser) {
            throw BusinessException.conflict(
                    "RESERVATION_QUOTA_EXCEEDED", "未关闭预约数量已达上限（" + maxActivePerUser + "）");
        }
        return requester;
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
     * Free equipment goes straight to APPROVED, exactly as before payment existed.
     * Priced equipment stops at AWAITING_PAYMENT: it keeps the slot, but only for
     * the payment window, and an order is opened for the money.
     */
    private void approveOrBill(Reservation reservation, Equipment equipment, Instant now) {
        long amountCents = amountCentsFor(reservation, equipment);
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
            // A priced reservation whose slot has already begun cannot be given a
            // payment window at all: any window would run into time the user is
            // supposed to already be using, and closing it would take the slot away
            // mid-session.
            throw BusinessException.conflict(
                    "RESERVATION_START_ALREADY_PASSED", "预约开始时间已过，无法进入支付流程，请重新预约");
        }
        // Never let the window outlive the slot it is holding. A reservation
        // starting in two minutes must not get ten minutes to pay for it.
        Instant windowEnd = now.plus(paymentWindow);
        return windowEnd.isBefore(reservation.getStartTime())
                ? windowEnd
                : reservation.getStartTime();
    }

    /**
     * Price is per hour, charged per <em>started</em> minute and rounded up to the
     * cent so the platform never under-bills by a rounding error.
     *
     * <p>Every rounding is up, and every one of them matters. Both
     * {@code Duration.toMinutes()} and {@code toSeconds()} truncate, so rounding
     * at either boundary charges nothing for a short enough reservation — which
     * then falls through the {@code amount <= 0} branch and is silently treated
     * as free equipment. Reservations have no minimum length, so both were
     * reachable from the public API.
     */
    private long amountCentsFor(Reservation reservation, Equipment equipment) {
        long hourlyPriceCents = equipment.getHourlyPriceCents();
        if (hourlyPriceCents <= 0) {
            return 0L;
        }
        Duration duration = Duration.between(reservation.getStartTime(), reservation.getEndTime());
        // Round up below the second first. toSeconds() truncates just like
        // toMinutes() did, so rounding only at the minute boundary still prices a
        // 500ms reservation at zero and drops it back into the free path.
        long startedSeconds = duration.getNano() > 0 ? duration.getSeconds() + 1 : duration.getSeconds();
        long startedMinutes = Math.ceilDiv(startedSeconds, 60L);
        // Bounded by the max-duration rule and the price ceiling on Equipment, so
        // this cannot overflow in practice — exact rather than wrapping if it ever does.
        return Math.ceilDiv(Math.multiplyExact(hourlyPriceCents, startedMinutes), 60L);
    }

    private String decisionDetail(Reservation reservation) {
        return reservation.getStatus() == ReservationStatus.AWAITING_PAYMENT
                ? "预约审批通过，等待支付"
                : "预约审批";
    }

    @Transactional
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

    @Transactional
    public ReservationResponse complete(Long reservationId) {
        PlatformUser actor = currentUserService.getRequiredUser();
        ensureTeacherOrAdmin(actor);
        Reservation reservation = lockEquipmentAndReservation(reservationId);
        // APPROVED (free) and PAID (settled) are the two confirmed forms.
        if (!ReservationStatuses.CONFIRMED.contains(reservation.getStatus())) {
            throw BusinessException.conflict("RESERVATION_NOT_COMPLETABLE", "只有已批准或已支付预约可以完成");
        }
        Long equipmentId = reservation.getEquipment().getId();
        reservation.complete();
        equipmentStatusService.sync(equipmentId);
        auditLogService.record(actor, "RESERVATION_COMPLETED", "RESERVATION", reservation.getId(), "确认设备使用完成");
        return ReservationResponse.from(reservation);
    }

    @Transactional(readOnly = true)
    public Page<ReservationResponse> findAll(ReservationStatus status, Long equipmentId,
                                             Instant from, Instant to, Pageable pageable) {
        PlatformUser actor = currentUserService.getRequiredUser();
        if (from != null && to != null && !from.isBefore(to)) {
            throw BusinessException.badRequest("INVALID_TIME_WINDOW", "开始时间必须早于结束时间");
        }
        Specification<Reservation> specification = buildSearchSpecification(status, equipmentId, from, to, actor);
        Page<Reservation> page = reservationRepository.findAll(specification, pageable);
        Map<Long, List<ReservationConflict>> conflicts = conflictsFor(page.getContent(), actor);
        return page.map(reservation -> ReservationResponse.from(
                reservation, conflicts.getOrDefault(reservation.getId(), List.of())));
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

    private static Specification<Reservation> buildSearchSpecification(ReservationStatus status, Long equipmentId,
                                                                       Instant from, Instant to, PlatformUser actor) {
        Specification<Reservation> specification = (root, query, builder) -> builder.conjunction();
        // Reservations touching [from, to): what a calendar for that window has to draw.
        if (from != null) {
            specification = specification.and((root, query, builder) ->
                    builder.greaterThan(root.get("endTime"), from));
        }
        if (to != null) {
            specification = specification.and((root, query, builder) ->
                    builder.lessThan(root.get("startTime"), to));
        }
        if (status != null) {
            specification = specification.and((root, query, builder) -> builder.equal(root.get("status"), status));
        }
        if (equipmentId != null) {
            specification = specification.and((root, query, builder) ->
                    builder.equal(root.get("equipment").get("id"), equipmentId));
        }
        if (actor.getRole() == UserRole.STUDENT) {
            return specification.and((root, query, builder) ->
                    builder.equal(root.get("requesterId"), actor.getId()));
        }
        if (actor.getRole() == UserRole.TECHNICIAN) {
            // Technicians care about equipment availability, so they only see
            // reservations that are pending or hold the slot.
            return specification.and((root, query, builder) ->
                    root.get("status").in(ReservationStatus.PENDING, ReservationStatus.APPROVED,
                            ReservationStatus.AWAITING_PAYMENT, ReservationStatus.PAID));
        }
        return specification;
    }

    /**
     * One query for the whole page instead of one per pending row. Uses the same
     * statuses and overlap rule as {@link #ensureNoConflict}, so a non-empty list
     * means approval would answer RESERVATION_CONFLICT right now. It is a hint,
     * not a lock: approval still re-checks under the equipment row lock.
     */
    private Map<Long, List<ReservationConflict>> conflictsFor(List<Reservation> reservations, PlatformUser actor) {
        List<Reservation> pending = reservations.stream()
                .filter(reservation -> reservation.getStatus() == ReservationStatus.PENDING)
                .toList();
        if (pending.isEmpty()) {
            return Map.of();
        }
        TimeBounds bounds = boundingWindow(pending);
        Set<Long> equipmentIds = pending.stream()
                .map(reservation -> reservation.getEquipment().getId())
                .collect(Collectors.toSet());
        List<Reservation> candidates = reservationRepository.findOverlappingCandidates(
                equipmentIds, OCCUPIED_STATUSES, bounds.end(), bounds.start());

        Map<Long, List<ReservationConflict>> result = new HashMap<>();
        for (Reservation request : pending) {
            List<ReservationConflict> clashes = clashesForRequest(request, candidates, actor);
            if (!clashes.isEmpty()) {
                result.put(request.getId(), clashes);
            }
        }
        return result;
    }

    private static TimeBounds boundingWindow(List<Reservation> pending) {
        Instant windowStart = pending.stream().map(Reservation::getStartTime).min(Comparator.naturalOrder()).orElseThrow();
        Instant windowEnd = pending.stream().map(Reservation::getEndTime).max(Comparator.naturalOrder()).orElseThrow();
        return new TimeBounds(windowStart, windowEnd);
    }

    private static List<ReservationConflict> clashesForRequest(Reservation request, List<Reservation> candidates,
                                                             PlatformUser actor) {
        Long equipmentId = request.getEquipment().getId();
        return candidates.stream()
                .filter(held -> held.getEquipment().getId().equals(equipmentId))
                .filter(held -> held.overlaps(request.getStartTime(), request.getEndTime()))
                .map(held -> toConflict(held, actor))
                .toList();
    }

    private static ReservationConflict toConflict(Reservation held, PlatformUser actor) {
        // Students only ever see their own reservations; a clash tells them
        // the slot is taken, not by whom.
        String visibleRequester = actor.getRole() == UserRole.STUDENT && !held.getRequesterId().equals(actor.getId())
                ? null : held.getRequesterName();
        return new ReservationConflict(
                held.getId(), held.getStartTime(), held.getEndTime(), held.getStatus(), visibleRequester);
    }

    private record TimeBounds(Instant start, Instant end) {
    }

    /** Row lock on the requester, so two requests from one user cannot both pass the quota check. */
    private void lockUser(Long userId) {
        userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> BusinessException.unauthorized(
                        "CURRENT_USER_NOT_FOUND", "当前登录用户不存在"));
    }

    /**
     * Reservation state changes and work-order creation both touch the same
     * equipment + reservation rows. Always acquire the equipment row first,
     * then the reservation row, so concurrent approval/cancel/complete and
     * fault reporting cannot form an Equipment <-> Reservation deadlock cycle.
     */
    private Reservation lockEquipmentAndReservation(Long reservationId) {
        Long equipmentId = reservationRepository.findEquipmentIdById(reservationId)
                .orElseThrow(() -> BusinessException.notFound("RESERVATION_NOT_FOUND", "预约不存在"));

        equipmentRepository.findByIdForUpdate(equipmentId)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));

        return reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> BusinessException.notFound("RESERVATION_NOT_FOUND", "预约不存在"));
    }

    private void ensureTeacherOrAdmin(PlatformUser actor) {
        if (actor.getRole() != UserRole.TEACHER && actor.getRole() != UserRole.ADMIN) {
            throw BusinessException.forbidden("RESERVATION_DECISION_FORBIDDEN", "当前角色无权审批或完成预约");
        }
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

    private void ensureNoConflict(Long equipmentId, Instant start, Instant end, Long excludeId) {
        // The caller owns the equipment PK lock, so other slot writers cannot
        // introduce a conflicting reservation until this transaction completes.
        // Keep the current read; READ_COMMITTED avoids RR gap locking on the
        // conflict range, including ranges that contain no reservations.
        if (!reservationRepository.findConflictsForUpdate(
                equipmentId, OCCUPIED_STATUSES, end, start, excludeId).isEmpty()) {
            throw BusinessException.conflict("RESERVATION_CONFLICT", "该设备在所选时间段已有预约");
        }
    }
}
