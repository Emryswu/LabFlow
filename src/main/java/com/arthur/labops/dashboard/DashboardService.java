package com.arthur.labops.dashboard;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import jakarta.persistence.criteria.Predicate;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationResponse;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.user.SystemAccountInitializer;
import com.arthur.labops.user.UserRole;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderCategory;
import com.arthur.labops.workorder.WorkOrderPriority;
import com.arthur.labops.workorder.WorkOrderResponse;
import com.arthur.labops.workorder.WorkOrderSpecifications;
import com.arthur.labops.workorder.WorkOrderStatus;

@Service
public class DashboardService {

    /** 两周：本周和上周对比，用于卡片上的周环比。 */
    public static final int TREND_DAYS = 14;

    private static final PageRequest UPCOMING_PREVIEW =
            PageRequest.of(0, 4, Sort.by("startTime", "id"));
    private static final PageRequest WORK_ORDER_PREVIEW =
            PageRequest.of(0, 3, Sort.by(Sort.Direction.DESC, "createdAt", "id"));

    private final PlatformUserRepository userRepository;
    private final EquipmentRepository equipmentRepository;
    private final ReservationRepository reservationRepository;
    private final FaultWorkOrderRepository workOrderRepository;
    private final CurrentUserService currentUserService;
    private final DashboardTrendQuery trendQuery;

    public DashboardService(PlatformUserRepository userRepository,
                            EquipmentRepository equipmentRepository,
                            ReservationRepository reservationRepository,
                            FaultWorkOrderRepository workOrderRepository,
                            CurrentUserService currentUserService,
                            DashboardTrendQuery trendQuery) {
        this.userRepository = userRepository;
        this.equipmentRepository = equipmentRepository;
        this.reservationRepository = reservationRepository;
        this.workOrderRepository = workOrderRepository;
        this.currentUserService = currentUserService;
        this.trendQuery = trendQuery;
    }

    @Transactional(readOnly = true)
    public DashboardStatsResponse getStats() {
        PlatformUser actor = currentUserService.getRequiredUser();
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        Instant dayStart = today.atStartOfDay(zone).toInstant();
        Instant dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant();
        Set<WorkOrderStatus> openStatuses = WorkOrderStatus.ACTIVE;
        EnumSet<WorkOrderPriority> highPriorities = EnumSet.of(
                WorkOrderPriority.URGENT, WorkOrderPriority.HIGH);
        return new DashboardStatsResponse(
                // 排除平台自己的账号：它只是平台为自己生成的记录所指向的外键目标，不是平台用户。
                userRepository.countByUsernameNot(SystemAccountInitializer.SYSTEM_USERNAME),
                equipmentRepository.count(),
                equipmentRepository.countByStatus(EquipmentStatus.AVAILABLE),
                equipmentRepository.countByStatus(EquipmentStatus.MAINTENANCE),
                equipmentRepository.countByStatus(EquipmentStatus.IN_USE),
                equipmentRepository.countByStatus(EquipmentStatus.RETIRED),
                reservationRepository.countByStatus(ReservationStatus.PENDING),
                reservationRepository.countByStatus(ReservationStatus.APPROVED),
                // 只统计仍在日程上的预约，区间为 [今天 00:00, 明天 00:00)。
                reservationRepository.countByStartTimeGreaterThanEqualAndStartTimeLessThanAndStatusIn(
                        dayStart, dayEnd, ReservationStatuses.SCHEDULED),
                workOrderRepository.countByStatusIn(openStatuses),
                workOrderRepository.countByPriorityAndStatusIn(WorkOrderPriority.URGENT, openStatuses),
                // 对账任务生成、还没人关闭的差错工单。
                workOrderRepository.countByCategoryAndStatusIn(WorkOrderCategory.PAYMENT_DISCREPANCY, openStatuses),
                reservationRepository.countByRequesterIdAndStatus(actor.getId(), ReservationStatus.PENDING),
                reservationRepository.countByRequesterIdAndStatusIn(
                        actor.getId(), ReservationStatuses.ACTIVE_BY_USER),
                workOrderRepository.countByReporterIdAndCategory(actor.getId(), WorkOrderCategory.FAULT),
                workOrderRepository.count(WorkOrderSpecifications.claimable()),
                workOrderRepository.count(WorkOrderSpecifications.inProgressForTechnician(actor.getId())),
                workOrderRepository.count(WorkOrderSpecifications.visibleToTechnician(actor.getId())
                        .and((root, query, builder) -> builder.and(
                                root.get("status").in(openStatuses), root.get("priority").in(highPriorities)))));
    }

    /** 工作队列先按当前角色和业务状态筛选，再取预览；近期活动的取样不参与。 */
    @Transactional(readOnly = true)
    public DashboardQueuesResponse getQueues() {
        PlatformUser actor = currentUserService.getRequiredUser();
        return switch (actor.getRole()) {
            case TEACHER -> new DashboardQueuesResponse(
                    reservationRepository.findByStatusInAndEndTimeAfter(
                            ReservationStatuses.ACTIVE_BY_USER, Instant.now(), UPCOMING_PREVIEW)
                            .stream().map(ReservationResponse::from).toList(),
                    List.of(), List.of(), List.of());
            case TECHNICIAN -> new DashboardQueuesResponse(List.of(),
                    workOrderPreview(WorkOrderSpecifications.claimable()),
                    workOrderPreview(WorkOrderSpecifications.inProgressForTechnician(actor.getId())), List.of());
            case ADMIN -> new DashboardQueuesResponse(List.of(), List.of(), List.of(),
                    workOrderPreview((root, query, builder) -> root.get("status").in(WorkOrderStatus.ACTIVE)));
            case STUDENT -> new DashboardQueuesResponse(List.of(), List.of(), List.of(), List.of());
        };
    }

    private List<WorkOrderResponse> workOrderPreview(Specification<FaultWorkOrder> specification) {
        return workOrderRepository.findAll(specification, WORK_ORDER_PREVIEW)
                .stream().map(WorkOrderResponse::from).toList();
    }

    /**
     * 看板卡片的每日计数。可见范围和列表接口一致：学生只看自己的预约和故障报修，
     * 只有管理员能看到支付差错工单，技术员的“已解决”序列是他自己关闭的工单。
     */
    @Transactional(readOnly = true)
    public DashboardTrendsResponse getTrends() {
        PlatformUser actor = currentUserService.getRequiredUser();
        ZoneId zone = ZoneId.systemDefault();
        LocalDate firstDay = LocalDate.now(zone).minusDays(TREND_DAYS - 1);
        Instant from = firstDay.atStartOfDay(zone).toInstant();
        Instant to = firstDay.plusDays(TREND_DAYS).atStartOfDay(zone).toInstant();

        List<Instant> reservationsCreated = trendQuery.timestamps(
                Reservation.class, "createdAt", from, to, reservationScope(actor, false));
        List<Instant> reservationsScheduled = trendQuery.timestamps(
                Reservation.class, "startTime", from, to, reservationScope(actor, true));
        List<Instant> workOrdersCreated = trendQuery.timestamps(
                FaultWorkOrder.class, "createdAt", from, to, workOrderScope(actor, false));
        List<Instant> workOrdersResolved = trendQuery.timestamps(
                FaultWorkOrder.class, "resolvedAt", from, to, workOrderScope(actor, true));
        List<Long> discrepancies = actor.getRole() == UserRole.ADMIN
                ? DailyBuckets.count(trendQuery.timestamps(FaultWorkOrder.class, "createdAt", from, to,
                        (root, builder) -> List.of(builder.equal(root.get("category"),
                                WorkOrderCategory.PAYMENT_DISCREPANCY))),
                        firstDay, TREND_DAYS, zone)
                : null;

        return new DashboardTrendsResponse(
                DailyBuckets.days(firstDay, TREND_DAYS),
                DailyBuckets.count(reservationsCreated, firstDay, TREND_DAYS, zone),
                DailyBuckets.count(reservationsScheduled, firstDay, TREND_DAYS, zone),
                DailyBuckets.count(workOrdersCreated, firstDay, TREND_DAYS, zone),
                DailyBuckets.count(workOrdersResolved, firstDay, TREND_DAYS, zone),
                discrepancies);
    }

    private static DashboardTrendQuery.Filter<Reservation> reservationScope(PlatformUser actor, boolean scheduledOnly) {
        return (root, builder) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (actor.getRole() == UserRole.STUDENT) {
                predicates.add(builder.equal(root.get("requesterId"), actor.getId()));
            }
            if (scheduledOnly) {
                predicates.add(root.get("status").in(ReservationStatuses.SCHEDULED));
            }
            return predicates;
        };
    }

    private static DashboardTrendQuery.Filter<FaultWorkOrder> workOrderScope(PlatformUser actor, boolean resolved) {
        return (root, builder) -> {
            List<Predicate> predicates = new ArrayList<>();
            // 管理员统计所有工单，和统计数据里的 workOrdersOpen 保持一致；其他人在
            // 工单列表里本来就看不到对账工单。
            if (actor.getRole() != UserRole.ADMIN) {
                predicates.add(builder.equal(root.get("category"), WorkOrderCategory.FAULT));
            }
            if (actor.getRole() == UserRole.STUDENT) {
                predicates.add(builder.equal(root.get("reporterId"), actor.getId()));
            }
            if (resolved && actor.getRole() == UserRole.TECHNICIAN) {
                predicates.add(builder.equal(root.get("assigneeId"), actor.getId()));
            }
            return predicates;
        };
    }
}
