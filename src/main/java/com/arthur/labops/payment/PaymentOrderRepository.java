package com.arthur.labops.payment;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentOrderRepository extends JpaRepository<PaymentOrder, Long> {

    interface Routing {
        Long getReservationId();
        Long getEquipmentId();
    }

    Optional<PaymentOrder> findByOrderNo(String orderNo);

    @Query("""
            select paymentOrder.reservationId as reservationId,
                   paymentOrder.equipmentId as equipmentId
            from PaymentOrder paymentOrder
            where paymentOrder.orderNo = :orderNo
            """)
    Optional<Routing> findRoutingByOrderNo(@Param("orderNo") String orderNo);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select paymentOrder from PaymentOrder paymentOrder where paymentOrder.orderNo = :orderNo")
    Optional<PaymentOrder> findByOrderNoForUpdate(@Param("orderNo") String orderNo);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select paymentOrder from PaymentOrder paymentOrder where paymentOrder.reservationId = :reservationId")
    Optional<PaymentOrder> findByReservationIdForUpdate(@Param("reservationId") Long reservationId);

    @Query("select paymentOrder from PaymentOrder paymentOrder where paymentOrder.orderNo in :orderNos")
    List<PaymentOrder> findAllByOrderNoIn(@Param("orderNos") List<String> orderNos);

    @Query("select paymentOrder from PaymentOrder paymentOrder where paymentOrder.reservationId in :reservationIds")
    List<PaymentOrder> findAllByReservationIdIn(@Param("reservationIds") List<Long> reservationIds);
}
