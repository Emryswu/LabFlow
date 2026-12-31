package com.arthur.labops.aicopilot;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.aicopilot.AiCopilotRequests.BatchExperimentItem;
import com.arthur.labops.aicopilot.AiCopilotRequests.MaintenanceWindowItem;
import com.arthur.labops.aicopilot.AiCopilotRequests.MilpOptimizeRequest;
import com.arthur.labops.aicopilot.AiCopilotRequests.ReconciliationDiagnoseRequest;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentRequest;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentTransaction;
import com.arthur.labops.payment.PaymentTransactionRepository;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderCategory;
import com.arthur.labops.workorder.WorkOrderStatus;

/**
 * AI Copilot 专属只读数据库快照装配器。
 *
 * <p>严格遵守 LabFlow「临界区与数据库事务内不发外部 IO」准则：
 * 本组件在极短的 {@code @Transactional(readOnly = true)} 中从既有表读出纯 Map 快照并立刻释放连接，
 * 随后由 {@link AiCopilotService} 在事务外发起对 Python Sidecar 的 HTTP 调用。
 */
@Component
public class AiCopilotSnapshotReader {

    private static final Set<WorkOrderStatus> OPEN_WORK_ORDER_STATUSES = Set.copyOf(EnumSet.of(
            WorkOrderStatus.SUBMITTED,
            WorkOrderStatus.ASSIGNED,
            WorkOrderStatus.IN_PROGRESS));

    private static final Set<ReservationStatus> ALL_RESERVATION_STATUSES =
            Set.copyOf(EnumSet.allOf(ReservationStatus.class));

    private final EquipmentRepository equipmentRepository;
    private final ReservationRepository reservationRepository;
    private final FaultWorkOrderRepository workOrderRepository;
    private final PaymentOrderRepository paymentOrderRepository;
    private final PaymentRequestRepository paymentRequestRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;

    public AiCopilotSnapshotReader(EquipmentRepository equipmentRepository,
                                   ReservationRepository reservationRepository,
                                   FaultWorkOrderRepository workOrderRepository,
                                   PaymentOrderRepository paymentOrderRepository,
                                   PaymentRequestRepository paymentRequestRepository,
                                   PaymentTransactionRepository paymentTransactionRepository) {
        this.equipmentRepository = equipmentRepository;
        this.reservationRepository = reservationRepository;
        this.workOrderRepository = workOrderRepository;
        this.paymentOrderRepository = paymentOrderRepository;
        this.paymentRequestRepository = paymentRequestRepository;
        this.paymentTransactionRepository = paymentTransactionRepository;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> loadMilpSchedulePayload(MilpOptimizeRequest request, Instant now) {
        if (!request.windowEnd().isAfter(request.windowStart())) {
            throw BusinessException.badRequest("INVALID_TIME_WINDOW", "规划窗口结束时间必须晚于开始时间");
        }

        List<Equipment> equipments;
        if (request.equipmentIds() != null && !request.equipmentIds().isEmpty()) {
            equipments = equipmentRepository.findAllById(request.equipmentIds()).stream()
                    .sorted(Comparator.comparing(Equipment::getId))
                    .toList();
        } else {
            equipments = equipmentRepository.findAll().stream()
                    .sorted(Comparator.comparing(Equipment::getId))
                    .toList();
        }
        if (equipments.isEmpty()) {
            throw BusinessException.notFound("NO_EQUIPMENT_AVAILABLE", "未找到可用于排期优化的设备");
        }

        List<Long> equipmentIds = equipments.stream().map(Equipment::getId).toList();
        List<Reservation> occupiedReservations = reservationRepository.findOverlappingCandidates(
                equipmentIds,
                ReservationStatuses.OCCUPIED,
                request.windowEnd(),
                request.windowStart());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("now", now.toString());
        payload.put("window_start", request.windowStart().toString());
        payload.put("window_end", request.windowEnd().toString());
        payload.put("slot_minutes", request.slotMinutes() != null ? request.slotMinutes() : 30);
        payload.put("equipments", equipments.stream().map(this::toEquipmentSnapshot).toList());
        payload.put("existing_reservations", occupiedReservations.stream().map(this::toReservationSnapshot).toList());
        payload.put("maintenance_windows", toMaintenanceWindows(request.maintenanceWindows()));
        payload.put("requests", request.requests().stream().map(this::toBatchExperimentPayload).toList());
        return payload;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> loadPredictiveMaintenancePayload(int horizonDays,
                                                                int maintenanceDurationMinutes,
                                                                Instant now) {
        List<Equipment> equipments = equipmentRepository.findAll().stream()
                .filter(eq -> eq.getStatus() != EquipmentStatus.RETIRED)
                .sorted(Comparator.comparing(Equipment::getId))
                .toList();
        if (equipments.isEmpty()) {
            throw BusinessException.notFound("NO_ACTIVE_EQUIPMENT", "当前暂无在册非退役设备可供评估");
        }

        List<Long> eqIds = equipments.stream().map(Equipment::getId).toList();
        Instant past30d = now.minus(Duration.ofDays(30));
        Instant past7d = now.minus(Duration.ofDays(7));
        Instant past90d = now.minus(Duration.ofDays(90));
        Instant futureEnd = now.plus(Duration.ofDays(horizonDays));

        List<Reservation> windowReservations = reservationRepository.findOverlappingCandidates(
                eqIds, ALL_RESERVATION_STATUSES, futureEnd, past30d);
        Map<Long, List<Reservation>> reservationsByEq = windowReservations.stream()
                .collect(Collectors.groupingBy(r -> r.getEquipment().getId()));

        // 仅统计真实设备故障工单（FAULT），排除财务差账工单（PAYMENT_DISCREPANCY）
        List<FaultWorkOrder> faultOrders = workOrderRepository.findAll().stream()
                .filter(wo -> wo.getCategory() == WorkOrderCategory.FAULT)
                .toList();
        Map<Long, List<FaultWorkOrder>> faultsByEq = faultOrders.stream()
                .collect(Collectors.groupingBy(wo -> wo.getEquipment().getId()));

        List<Map<String, Object>> telemetryList = new ArrayList<>(equipments.size());
        for (Equipment eq : equipments) {
            List<Reservation> eqRes = reservationsByEq.getOrDefault(eq.getId(), List.of());
            List<FaultWorkOrder> eqFaults = faultsByEq.getOrDefault(eq.getId(), List.of());

            double utilization7dRatio = computeUtilization7dRatio(eqRes, past7d, now);
            int longSessionCount30d = (int) eqRes.stream()
                    .filter(r -> r.getStatus() == ReservationStatus.COMPLETED
                            || ReservationStatuses.OCCUPIED.contains(r.getStatus()))
                    .filter(r -> r.getStartTime().isAfter(past30d) && !r.getStartTime().isAfter(now))
                    .filter(r -> Duration.between(r.getStartTime(), r.getEndTime()).toMinutes() >= 240)
                    .count();
            int abnormalCancelRefund30d = (int) eqRes.stream()
                    .filter(r -> r.getStatus() == ReservationStatus.CANCELLED
                            || r.getStatus() == ReservationStatus.REFUNDING)
                    .filter(r -> r.getCreatedAt().isAfter(past30d))
                    .count();

            int faultCount90d = (int) eqFaults.stream()
                    .filter(wo -> wo.getCreatedAt().isAfter(past90d))
                    .count();
            int openFaults = (int) eqFaults.stream()
                    .filter(wo -> OPEN_WORK_ORDER_STATUSES.contains(wo.getStatus()))
                    .count();

            double mtbfHours = estimateMtbfHours(eqFaults, faultCount90d);
            double hoursSinceLastMaintenance = estimateHoursSinceMaintenance(eq, eqFaults, now);

            List<Map<String, Object>> upcomingOccupied = eqRes.stream()
                    .filter(r -> ReservationStatuses.OCCUPIED.contains(r.getStatus()))
                    .filter(r -> r.getEndTime().isAfter(now) && r.getStartTime().isBefore(futureEnd))
                    .sorted(Comparator.comparing(Reservation::getStartTime).thenComparing(Reservation::getId))
                    .map(this::toReservationSnapshot)
                    .toList();

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("equipment", toEquipmentSnapshot(eq));
            item.put("utilization_7d_ratio", Math.round(utilization7dRatio * 10000.0) / 10000.0);
            item.put("long_session_count_30d", longSessionCount30d);
            item.put("fault_work_order_count_90d", faultCount90d);
            item.put("open_fault_work_orders", openFaults);
            item.put("mtbf_hours", Math.round(mtbfHours * 100.0) / 100.0);
            item.put("hours_since_last_maintenance", Math.round(hoursSinceLastMaintenance * 100.0) / 100.0);
            item.put("abnormal_cancel_refund_count_30d", abnormalCancelRefund30d);
            item.put("upcoming_reservations", upcomingOccupied);
            telemetryList.add(item);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("now", now.toString());
        payload.put("horizon_days", horizonDays);
        payload.put("maintenance_duration_minutes", maintenanceDurationMinutes);
        payload.put("equipments", telemetryList);
        return payload;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> loadWorkOrderTriagePayload(Long workOrderId, Instant now) {
        FaultWorkOrder workOrder = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> BusinessException.notFound(
                        "WORK_ORDER_NOT_FOUND",
                        "未找到编号为 " + workOrderId + " 的故障工单"));
        Equipment equipment = workOrder.getEquipment();

        List<Reservation> openReservations = reservationRepository.findOverlappingCandidates(
                List.of(equipment.getId()),
                ReservationStatuses.OPEN,
                now.plus(Duration.ofDays(60)),
                now.minus(Duration.ofDays(7)));

        List<Long> openReservationIds = openReservations.stream()
                .map(Reservation::getId)
                .toList();
        List<Map<String, Object>> paymentOrderSnapshots = openReservationIds.isEmpty()
                ? List.of()
                : paymentOrderRepository.findAllByReservationIdIn(openReservationIds).stream()
                        .sorted(Comparator.comparing(PaymentOrder::getReservationId))
                        .map(this::toPaymentOrderSnapshot)
                        .toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("equipment_id", equipment.getId());
        payload.put("title", workOrder.getTitle());
        payload.put("description", workOrder.getDescription());
        payload.put("now", now.toString());
        payload.put("equipment_snapshot", toEquipmentSnapshot(equipment));
        payload.put("reservations_override", openReservations.stream().map(this::toReservationSnapshot).toList());
        payload.put("payment_orders_override", paymentOrderSnapshots);
        return payload;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> loadReconciliationDiagnosePayload(ReconciliationDiagnoseRequest request, Instant now) {
        if (request == null || request.billLines() == null) {
            throw BusinessException.badRequest("MISSING_CHANNEL_BILL", "Provide the settlement bill lines explicitly");
        }
        LocalDate settlementDate;
        try {
            settlementDate = request.settlementDate() != null && !request.settlementDate().isBlank()
                    ? LocalDate.parse(request.settlementDate())
                    : LocalDate.ofInstant(now, ZoneOffset.UTC);
        } catch (DateTimeParseException invalidDate) {
            throw BusinessException.badRequest("INVALID_SETTLEMENT_DATE", "Invalid settlement date");
        }
        Instant from = settlementDate.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = settlementDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        List<PaymentOrder> orders = paymentOrderRepository.findAll();
        List<PaymentTransaction> transactions = paymentTransactionRepository.findByOccurredAtWindow(from, to);
        List<PaymentRequest> outboundRequests = paymentRequestRepository.findAll();

        Set<Long> relatedReservationIds = orders.stream()
                .map(PaymentOrder::getReservationId)
                .collect(Collectors.toSet());
        List<Reservation> relatedReservations = relatedReservationIds.isEmpty()
                ? List.of()
                : reservationRepository.findAllById(relatedReservationIds);

        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("orders", orders.stream().map(this::toPaymentOrderSnapshot).toList());
        ledger.put("transactions", transactions.stream().map(this::toTransactionSnapshot).toList());
        ledger.put("outbound_requests", outboundRequests.stream().map(this::toPaymentRequestSnapshot).toList());
        ledger.put("reservations", relatedReservations.stream().map(this::toReservationSnapshot).toList());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("settlement_date", settlementDate.toString());
        payload.put("now", now.toString());
        payload.put("bill_lines", request.billLines());
        payload.put("ledger", ledger);
        return payload;
    }

    private double computeUtilization7dRatio(List<Reservation> eqRes, Instant past7d, Instant now) {
        long occupiedMinutes = 0L;
        for (Reservation r : eqRes) {
            if (r.getStatus() != ReservationStatus.COMPLETED
                    && !ReservationStatuses.OCCUPIED.contains(r.getStatus())) {
                continue;
            }
            Instant overlapStart = r.getStartTime().isAfter(past7d) ? r.getStartTime() : past7d;
            Instant overlapEnd = r.getEndTime().isBefore(now) ? r.getEndTime() : now;
            if (overlapEnd.isAfter(overlapStart)) {
                occupiedMinutes += Duration.between(overlapStart, overlapEnd).toMinutes();
            }
        }
        return Math.min(1.0, occupiedMinutes / (7.0 * 24.0 * 60.0));
    }

    private double estimateMtbfHours(List<FaultWorkOrder> eqFaults, int faultCount90d) {
        if (eqFaults.size() >= 2) {
            List<FaultWorkOrder> sorted = eqFaults.stream()
                    .sorted(Comparator.comparing(FaultWorkOrder::getCreatedAt))
                    .toList();
            long totalGapMinutes = 0L;
            for (int i = 1; i < sorted.size(); i++) {
                long gap = Duration.between(sorted.get(i - 1).getCreatedAt(), sorted.get(i).getCreatedAt()).toMinutes();
                totalGapMinutes += Math.max(60L, gap);
            }
            return Math.max(12.0, (totalGapMinutes / 60.0) / (sorted.size() - 1));
        }
        if (faultCount90d == 1) {
            return 360.0;
        }
        return 720.0;
    }

    private double estimateHoursSinceMaintenance(Equipment equipment, List<FaultWorkOrder> eqFaults, Instant now) {
        Instant lastResolved = eqFaults.stream()
                .map(FaultWorkOrder::getResolvedAt)
                .filter(t -> t != null && !t.isAfter(now))
                .max(Instant::compareTo)
                .orElse(null);
        Instant reference = lastResolved;
        if (reference == null && equipment.getPurchaseDate() != null) {
            reference = equipment.getPurchaseDate().atStartOfDay().toInstant(ZoneOffset.UTC);
        }
        if (reference == null || reference.isAfter(now)) {
            return 120.0;
        }
        long minutes = Duration.between(reference, now).toMinutes();
        // 封顶 720 小时防止老设备出厂日期跨度过大导致威布尔生存函数直接溢出
        return Math.min(720.0, Math.max(1.0, minutes / 60.0));
    }

    private List<Map<String, Object>> toMaintenanceWindows(List<MaintenanceWindowItem> windows) {
        if (windows == null || windows.isEmpty()) {
            return List.of();
        }
        return windows.stream().map(w -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("equipment_id", w.equipmentId());
            m.put("start_time", w.startTime().toString());
            m.put("end_time", w.endTime().toString());
            m.put("reason", w.reason() != null && !w.reason().isBlank() ? w.reason() : "计划维护");
            return m;
        }).toList();
    }

    private Map<String, Object> toBatchExperimentPayload(BatchExperimentItem item) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("request_id", item.requestId());
        m.put("title", item.title());
        m.put("duration_minutes", item.durationMinutes());
        m.put("priority_weight", item.priorityWeight() != null ? item.priorityWeight() : 1.0);
        m.put("candidate_equipment_ids", item.candidateEquipmentIds() != null ? item.candidateEquipmentIds() : List.of());
        if (item.requiredCategory() != null && !item.requiredCategory().isBlank()) {
            m.put("required_category", item.requiredCategory());
        }
        if (item.earliestStart() != null) {
            m.put("earliest_start", item.earliestStart().toString());
        }
        if (item.latestEnd() != null) {
            m.put("latest_end", item.latestEnd().toString());
        }
        if (item.maxBudgetCents() != null) {
            m.put("max_budget_cents", item.maxBudgetCents());
        }
        return m;
    }

    private Map<String, Object> toEquipmentSnapshot(Equipment eq) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", eq.getId());
        m.put("code", eq.getCode());
        m.put("name", eq.getName());
        m.put("category", eq.getCategory());
        m.put("location", eq.getLocation());
        m.put("manufacturer", eq.getManufacturer() != null ? eq.getManufacturer() : "");
        m.put("model", eq.getModel() != null ? eq.getModel() : "");
        m.put("responsible_person", eq.getResponsiblePerson() != null ? eq.getResponsiblePerson() : "");
        m.put("status", eq.getStatus().name());
        m.put("hourly_price_cents", eq.getHourlyPriceCents());
        m.put("is_degraded_fallback", false);
        return m;
    }

    private Map<String, Object> toReservationSnapshot(Reservation r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("equipment_id", r.getEquipment().getId());
        m.put("requester_id", r.getRequesterId());
        m.put("requester_name", r.getRequesterName());
        m.put("purpose", r.getPurpose());
        m.put("start_time", r.getStartTime().toString());
        m.put("end_time", r.getEndTime().toString());
        m.put("status", r.getStatus().name());
        if (r.getPaymentDeadline() != null) {
            m.put("payment_deadline", r.getPaymentDeadline().toString());
        }
        return m;
    }

    private Map<String, Object> toPaymentOrderSnapshot(PaymentOrder o) {
        Map<String, Object> m = new HashMap<>();
        m.put("order_no", o.getOrderNo());
        m.put("reservation_id", o.getReservationId());
        m.put("equipment_id", o.getEquipmentId());
        m.put("payer_id", o.getPayerId());
        m.put("amount_cents", o.getAmountCents());
        m.put("paid_cents", o.getPaidCents());
        m.put("refunded_cents", o.getRefundedCents());
        m.put("status", o.getStatus().name());
        return m;
    }

    private Map<String, Object> toPaymentRequestSnapshot(PaymentRequest req) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("idempotency_key", req.getIdempotencyKey());
        m.put("order_no", req.getOrderNo());
        m.put("type", req.getType().name());
        m.put("amount_cents", req.getAmountCents());
        m.put("status", req.getStatus().name());
        m.put("attempts", req.getAttempts());
        m.put("channel_attempt", req.getChannelAttempt());
        if (req.getLastError() != null) {
            m.put("last_error", req.getLastError());
        }
        return m;
    }

    private Map<String, Object> toTransactionSnapshot(PaymentTransaction tx) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_no", tx.getOrderNo());
        m.put("idempotency_key", tx.getIdempotencyKey());
        m.put("type", tx.getType().name());
        m.put("amount_cents", tx.getAmountCents());
        m.put("channel_txn_id", tx.getChannelTxnId());
        m.put("status", tx.getChannelStatus());
        m.put("occurred_at", tx.getOccurredAt().toString());
        return m;
    }
}
