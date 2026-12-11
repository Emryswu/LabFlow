package com.arthur.labops.reservation.expiry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class ReservationDeadlineEventListener {

    private static final Logger log = LoggerFactory.getLogger(ReservationDeadlineEventListener.class);

    private final ReservationExpiryScheduler expiryScheduler;

    public ReservationDeadlineEventListener(ReservationExpiryScheduler expiryScheduler) {
        this.expiryScheduler = expiryScheduler;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDeadlineEvent(ReservationDeadlineEvent event) {
        try {
            switch (event.action()) {
                case ARM -> expiryScheduler.schedule(event.kind(), event.reservationId(), event.deadline());
                case DISARM -> expiryScheduler.cancel(event.kind(), event.reservationId(), event.deadline());
            }
        } catch (RuntimeException exception) {
            // 事务已经提交了。截止任务的登记只是叠加在数据库补偿扫描之上、尽力而为的优化，
            // 所以这里 broker 出错不能表现为业务调用失败。
            log.warn("Reservation deadline {} failed kind={} reservationId={}",
                    event.action(), event.kind(), event.reservationId(), exception);
        }
    }
}
