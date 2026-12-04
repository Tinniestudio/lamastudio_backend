package com.tinniestudio.api.modules.analytics.dto;

import java.util.List;

public record HourlyAnalyticsSummaryResponse(long totalWatchTimeSeconds, List<ContentAnalyticsHourlyDto> hourly) {
}