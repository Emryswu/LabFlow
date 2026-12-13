package com.arthur.labops.dashboard;

import java.util.List;

import com.arthur.labops.reservation.ReservationResponse;
import com.arthur.labops.workorder.WorkOrderResponse;

public record DashboardQueuesResponse(
        List<ReservationResponse> upcomingSchedule,
        List<WorkOrderResponse> claimPool,
        List<WorkOrderResponse> myInProgress,
        List<WorkOrderResponse> openOrders
) {
}
