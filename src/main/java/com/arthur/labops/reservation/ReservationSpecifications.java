package com.arthur.labops.reservation;

import java.time.Instant;

import org.springframework.data.jpa.domain.Specification;

import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.UserRole;

/** The filters behind the reservation list: what the caller asked for, narrowed to what their role may see. */
final class ReservationSpecifications {

    private ReservationSpecifications() {
    }

    static Specification<Reservation> search(ReservationStatus status, Long equipmentId,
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
        return visibleTo(specification, actor);
    }

    private static Specification<Reservation> visibleTo(Specification<Reservation> specification,
                                                        PlatformUser actor) {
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
}
