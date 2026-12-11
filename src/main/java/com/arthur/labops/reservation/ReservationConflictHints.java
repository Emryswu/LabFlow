package com.arthur.labops.reservation;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.UserRole;

/**
 * 列表页上每个待审批预约，以及已经占着重叠时段的那些预约，让审批人在点批准前就
 * 看到冲突。
 *
 * <p>整页只查一次，而不是每个待审批行查一次。使用的状态和重叠规则与
 * {@code ReservationService.ensureNoConflict} 相同，所以列表非空就意味着现在审批会
 * 返回 RESERVATION_CONFLICT。它只是提示，不是锁：审批时仍会在设备行锁下重新检查。
 */
@Component
class ReservationConflictHints {

    private final ReservationRepository reservationRepository;

    ReservationConflictHints(ReservationRepository reservationRepository) {
        this.reservationRepository = reservationRepository;
    }

    /** 以待审批预约 id 为键；没有冲突的行不放进来。 */
    Map<Long, List<ReservationConflict>> forPage(List<Reservation> reservations, PlatformUser actor) {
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
                equipmentIds, ReservationStatuses.OCCUPIED, bounds.end(), bounds.start());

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
        // 学生只能看到自己的预约；冲突提示只告诉他时段被占了，不告诉是谁占的。
        String visibleRequester = actor.getRole() == UserRole.STUDENT && !held.getRequesterId().equals(actor.getId())
                ? null : held.getRequesterName();
        return new ReservationConflict(
                held.getId(), held.getStartTime(), held.getEndTime(), held.getStatus(), visibleRequester);
    }

    private record TimeBounds(Instant start, Instant end) {
    }
}
