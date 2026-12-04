package com.tinniestudio.api.modules.analytics.dto;

import com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourly;

import java.time.Instant;
import java.util.UUID;

public record ContentAnalyticsHourlyDto(UUID contentId, Instant hourStart, Long watchTimeSeconds) {
    public static ContentAnalyticsHourlyDto from(ContentAnalyticsHourly e) {
        return new ContentAnalyticsHourlyDto(e.getContentId(), e.getHourStart(), e.getWatchTimeSeconds());
    }
}