package com.tinniestudio.api.modules.analytics.service;

import com.tinniestudio.api.modules.analytics.repository.ContentAnalyticsDailyRepository;
import com.tinniestudio.api.modules.analytics.repository.ContentAnalyticsHourlyRepository;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class AnalyticsEventProcessorTest {

    @Mock ContentRepository contentRepo;
    @Mock ContentAnalyticsDailyRepository dailyRepo;
    @Mock ContentAnalyticsHourlyRepository hourlyRepo;

    @InjectMocks AnalyticsEventProcessor processor;

    @Test
    void processWatchTimeEvent_updatesRunningTotalDailyAndHourly() {
        UUID contentId = UUID.randomUUID();

        processor.processWatchTimeEvent(contentId, 15L);

        verify(contentRepo).incrementWatchTimeSeconds(contentId, 15L);
        verify(dailyRepo).upsertWatchTimeEvent(eq(contentId), eq(LocalDate.now()), eq(15L));
        verify(hourlyRepo).upsertWatchTimeEvent(
                eq(contentId), eq(Instant.now().truncatedTo(ChronoUnit.HOURS)), eq(15L));
    }
}