package com.arthur.labops.reservation;

import java.time.Instant;

import org.springframework.data.jpa.domain.Specification;

import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.UserRole;

/** 预约列表背后的筛选：调用方要的条件，再收窄到他的角色能看的范围。 */
final class ReservationSpecifications {

    private ReservationSpecifications() {
    }

    static Specification<Reservation> search(ReservationStatus status, Long equipmentId,
                                             Instant from, Instant to, PlatformUser actor) {
        Specification<Reservation> specification = (root, query, builder) -> builder.conjunction();
        // 与 [from, to) 有交集的预约：这个时间窗口的日历上需要画出来的就是这些。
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
            // 技术员关心的是设备可不可用，所以只看待审批或占着时段的预约。
            return specification.and((root, query, builder) ->
                    root.get("status").in(ReservationStatus.PENDING, ReservationStatus.APPROVED,
                            ReservationStatus.AWAITING_PAYMENT, ReservationStatus.PAID));
        }
        return specification;
    }
}
