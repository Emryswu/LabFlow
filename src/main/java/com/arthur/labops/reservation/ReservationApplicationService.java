package com.arthur.labops.reservation;

import org.springframework.stereotype.Service;

import com.arthur.labops.reservation.lock.ReservationLock;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;

@Service
public class ReservationApplicationService {

    private final ReservationLock reservationLock;
    private final ReservationService reservationService;
    private final CurrentUserService currentUserService;

    public ReservationApplicationService(ReservationLock reservationLock,
                                         ReservationService reservationService,
                                         CurrentUserService currentUserService) {
        this.reservationLock = reservationLock;
        this.reservationService = reservationService;
        this.currentUserService = currentUserService;
    }

    public ReservationResponse create(CreateReservationRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        return reservationLock.withUserLock(actor.getId(), () -> {
            if (request.startTime() != null
                    && request.endTime() != null
                    && request.endTime().isAfter(request.startTime())) {
                return reservationLock.withSlotLocks(
                        request.equipmentId(),
                        request.startTime(),
                        request.endTime(),
                        () -> reservationService.create(request));
            }
            return reservationLock.withEquipmentLock(
                    request.equipmentId(),
                    () -> reservationService.create(request));
        });
    }
}
