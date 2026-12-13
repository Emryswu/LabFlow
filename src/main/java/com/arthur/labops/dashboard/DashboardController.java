package com.arthur.labops.dashboard;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/stats")
    DashboardStatsResponse getStats() {
        return dashboardService.getStats();
    }

    @GetMapping("/queues")
    DashboardQueuesResponse getQueues() {
        return dashboardService.getQueues();
    }

    @GetMapping("/trends")
    DashboardTrendsResponse getTrends() {
        return dashboardService.getTrends();
    }
}
