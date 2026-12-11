package com.arthur.labops.reservation.expiry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.arthur.labops.reservation.ReservationPaymentTimeoutService;

/**
 * 把“K 类型的第 N 个截止时间到了”转换成正确状态流转的唯一入口，本地调度器、
 * RabbitMQ 监听器和数据库补偿扫描共用，三条路径不会各自跑偏。
 */
@Component
public class ReservationDeadlineHandler {

    private static final Logger log = LoggerFactory.getLogger(ReservationDeadlineHandler.class);

    private final ReservationExpirationService expirationService;
    private final ReservationPaymentTimeoutService paymentTimeoutService;

    public ReservationDeadlineHandler(ReservationExpirationService expirationService,
                                      ReservationPaymentTimeoutService paymentTimeoutService) {
        this.expirationService = expirationService;
        this.paymentTimeoutService = paymentTimeoutService;
    }

    public boolean fire(ReservationDeadlineKind kind, Long reservationId) {
        boolean changed = switch (kind) {
            case APPROVAL -> expirationService.expireIfPending(reservationId);
            case PAYMENT -> paymentTimeoutService.closeIfPaymentWindowElapsed(reservationId);
        };
        log.info("Reservation deadline fired kind={} reservationId={} changed={}", kind, reservationId, changed);
        return changed;
    }
}
