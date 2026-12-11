package com.arthur.labops.workorder;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import com.arthur.labops.equipment.Equipment;

@Entity
@Table(name = "fault_work_orders")
public class FaultWorkOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "equipment_id", nullable = false)
    private Equipment equipment;

    @Column(name = "reporter_id", nullable = false)
    private Long reporterId;

    @Column(name = "reporter_name", nullable = false, length = 80)
    private String reporterName;

    @Column(nullable = false, length = 120)
    private String title;

    @Column(nullable = false, length = 1000)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private WorkOrderPriority priority;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private WorkOrderStatus status;

    @Column(name = "assignee_id")
    private Long assigneeId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    /**
     * 这张工单是否要求设备保持下线。
     *
     * <p>学生报修故意不影响设备使用（只取消报修人自己的预约），所以不能把
     * {@link com.arthur.labops.equipment.EquipmentStatusService} 推到 MAINTENANCE。
     * 有权限的人报修以及任何指派操作都会显式设置这个标志。
     */
    @Column(name = "equipment_taken_offline", nullable = false)
    private boolean equipmentTakenOffline;

    /**
     * 这张工单代表哪类问题。对账复用了这张表，在此之前的所有记录都是真实的设备故障。
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private WorkOrderCategory category = WorkOrderCategory.FAULT;

    /**
     * 这张工单对应的对账差错的稳定标识，故障报修时为 null。上面有唯一索引：同一天重跑
     * 对账不能堆出重复工单，靠的是这个索引而不是先读后写的检查。
     */
    @Column(name = "discrepancy_key", length = 160)
    private String discrepancyKey;

    @Version
    private long version;

    protected FaultWorkOrder() {
    }

    /**
     * 对账工单。永远不会让设备下线：账对不上和显微镜能不能用毫无关系。
     */
    public static FaultWorkOrder discrepancy(Equipment equipment, Long systemReporterId, String discrepancyKey,
                                             String title, String description, WorkOrderPriority priority) {
        FaultWorkOrder workOrder = new FaultWorkOrder(
                equipment, systemReporterId, SYSTEM_REPORTER_NAME, title, description, priority);
        workOrder.category = WorkOrderCategory.PAYMENT_DISCREPANCY;
        workOrder.discrepancyKey = discrepancyKey;
        return workOrder;
    }

    /** 平台为自己生成的工单上显示的名称。 */
    public static final String SYSTEM_REPORTER_NAME = "对账任务";

    public FaultWorkOrder(Equipment equipment, Long reporterId, String reporterName,
                          String title, String description, WorkOrderPriority priority) {
        this.equipment = equipment;
        this.reporterId = reporterId;
        this.reporterName = reporterName;
        this.title = title;
        this.description = description;
        this.priority = priority;
        this.status = WorkOrderStatus.SUBMITTED;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public void assign(Long assigneeId) {
        this.assigneeId = assigneeId;
        this.status = WorkOrderStatus.ASSIGNED;
        this.updatedAt = Instant.now();
    }

    /** 标记设备因为这张工单而保持下线。 */
    public void markEquipmentTakenOffline() {
        this.equipmentTakenOffline = true;
        this.updatedAt = Instant.now();
    }

    public void transitionTo(WorkOrderStatus targetStatus) {
        this.status = targetStatus;
        this.updatedAt = Instant.now();
        if (targetStatus == WorkOrderStatus.RESOLVED) {
            this.resolvedAt = this.updatedAt;
        } else if (targetStatus == WorkOrderStatus.IN_PROGRESS) {
            this.resolvedAt = null;
        }
    }

    public Long getId() { return id; }
    public Equipment getEquipment() { return equipment; }
    public Long getReporterId() { return reporterId; }
    public String getReporterName() { return reporterName; }
    public String getTitle() { return title; }
    public String getDescription() { return description; }
    public WorkOrderPriority getPriority() { return priority; }
    public WorkOrderStatus getStatus() { return status; }
    public Long getAssigneeId() { return assigneeId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getResolvedAt() { return resolvedAt; }
    public boolean isEquipmentTakenOffline() { return equipmentTakenOffline; }
    public WorkOrderCategory getCategory() { return category; }
    public String getDiscrepancyKey() { return discrepancyKey; }
}
