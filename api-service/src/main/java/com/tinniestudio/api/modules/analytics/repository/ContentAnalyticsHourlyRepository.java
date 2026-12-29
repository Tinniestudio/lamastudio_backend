package com.tinniestudio.api.modules.analytics.repository;

import com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourly;
import com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourlyId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface ContentAnalyticsHourlyRepository
                extends JpaRepository<ContentAnalyticsHourly, ContentAnalyticsHourlyId> {

        List<ContentAnalyticsHourly> findByContentIdAndHourStartBetweenOrderByHourStartAsc(
                        UUID contentId, Instant from, Instant to);

        /**
         * Batch variant for a partner's whole content catalog same rationale as the
         * daily/weekly repos.
         */
        List<ContentAnalyticsHourly> findByContentIdInAndHourStartBetweenOrderByHourStartAsc(
                        Collection<UUID> contentIds, Instant from, Instant to);

        @Transactional
        @Modifying
        @Query(nativeQuery = true, value = """
                        INSERT INTO content_analytics_hourly (content_id, hour_start, watch_time_seconds)
                        VALUES (:contentId, :hourStart, :deltaSeconds)
                        ON CONFLICT (content_id, hour_start) DO UPDATE
                        SET watch_time_seconds = content_analytics_hourly.watch_time_seconds + :deltaSeconds,
                            updated_at         = now()
                        """)
        void upsertWatchTimeEvent(@Param("contentId") UUID contentId,
                        @Param("hourStart") Instant hourStart,
                        @Param("deltaSeconds") long deltaSeconds);
}
