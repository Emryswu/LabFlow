package com.arthur.labops.workorder;

import java.util.Collection;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FaultWorkOrderRepository
        extends JpaRepository<FaultWorkOrder, Long>, JpaSpecificationExecutor<FaultWorkOrder> {

    /**
     * “这台设备上是否已经有一张真实故障工单未关闭？”这是防止重复报修的校验。
     * 对账工单在同一张表里，但不能挡住别人报告机器坏了。
     */
    boolean existsByEquipmentIdAndCategoryAndStatusIn(
            Long equipmentId, WorkOrderCategory category, Collection<WorkOrderStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_READ)
    Optional<FaultWorkOrder> findFirstByEquipmentIdAndCategoryAndStatusIn(
            Long equipmentId, WorkOrderCategory category, Collection<WorkOrderStatus> statuses);

    boolean existsByDiscrepancyKey(String discrepancyKey);

    long countByCategoryAndStatusIn(WorkOrderCategory category, Collection<WorkOrderStatus> statuses);

    /**
     * 只有真正让设备下线的工单才能把它推到 MAINTENANCE。学生报修不在其中，这样它有限的
     * 影响范围在下一次状态同步后依然保持。
     */
    boolean existsByEquipmentIdAndEquipmentTakenOfflineTrueAndStatusIn(
            Long equipmentId, Collection<WorkOrderStatus> statuses);

    @Query("select workOrder.equipment.id from FaultWorkOrder workOrder where workOrder.id = :id")
    Optional<Long> findEquipmentIdById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select workOrder from FaultWorkOrder workOrder where workOrder.id = :id")
    Optional<FaultWorkOrder> findByIdForUpdate(@Param("id") Long id);

    @Override
    @EntityGraph(attributePaths = "equipment")
    Page<FaultWorkOrder> findAll(Specification<FaultWorkOrder> specification, Pageable pageable);

    long countByStatusIn(Collection<WorkOrderStatus> statuses);

    long countByPriorityAndStatusIn(WorkOrderPriority priority, Collection<WorkOrderStatus> statuses);

    long countByReporterIdAndCategory(Long reporterId, WorkOrderCategory category);

    long countByAssigneeIdAndCategoryAndStatusIn(
            Long assigneeId, WorkOrderCategory category, Collection<WorkOrderStatus> statuses);
}
