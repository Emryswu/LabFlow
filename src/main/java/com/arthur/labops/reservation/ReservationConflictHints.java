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
 * For each pending reservation on a list page, the reservations already holding
 * an overlapping slot, so the approver sees the clash before clicking approve.
 *
 * <p>One query for the whole page instead of one per pending row. Uses the same
 * statuses and overlap rule as {@code ReservationService.ensureNoConflict}, so a
 * non-empty list means approval would answer RESERVATION_CONFLICT right now. It
 * is a hint, not a lock: approval still re-checks under the equipment row lock.
 */
@Component
class ReservationConflictHints {

    private final ReservationRepository reservationRepository;

    ReservationConflictHints(ReservationRepository reservationRepository) {
        this.reservationRepository = reservationRepository;
    }

    /** Keyed by pending reservation id; rows without a clash are left out. */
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
        // Students only ever see their own reservations; a clash tells them
        // the slot is taken, not by whom.
        String visibleRequester = actor.getRole() == UserRole.STUDENT && !held.getRequesterId().equals(actor.getId())
                ? null : held.getRequesterName();
        return new ReservationConflict(
                held.getId(), held.getStartTime(), held.getEndTime(), held.getStatus(), visibleRequester);
    }

    private record TimeBounds(Instant start, Instant end) {
    }
}
