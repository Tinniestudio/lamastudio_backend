package com.tinniestudio.api.modules.analytics.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Hourly watch-duration rollup for a piece of content. Maps to
 * content_analytics_hourly
 * (V63 migration). Watch duration only see ContentAnalyticsDaily/Weekly for
 * views/completions.
 */
@Entity
@Table(name = "content_analytics_hourly")
@IdClass(ContentAnalyticsHourlyId.class)
@Getter
@Setter
@NoArgsConstructor
public class ContentAnalyticsHourly {

    @Id
    @Column(name = "content_id", nullable = false)
    private UUID contentId;

    @Id
    @Column(name = "hour_start", nullable = false)
    private Instant hourStart;

    @Column(name = "watch_time_seconds", nullable = false)
    private Long watchTimeSeconds = 0L;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, insertable = false, updatable = false)
    private Instant updatedAt;
}
