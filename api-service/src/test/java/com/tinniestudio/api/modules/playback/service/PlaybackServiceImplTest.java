package com.tinniestudio.api.modules.playback.service;

import com.tinniestudio.api.modules.billing.service.SubscriptionService;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.episode.repository.EpisodeRepository;
import com.tinniestudio.api.modules.library.repository.WatchHistoryRepository;
import com.tinniestudio.api.modules.playback.dto.ProgressRequest;
import com.tinniestudio.api.modules.playback.repository.WatchProgressRepository;
import com.tinniestudio.api.modules.season.repository.SeasonRepository;
import com.tinniestudio.api.modules.upload.repository.VideoAssetRepository;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.entity.WatchProgress;
import com.tinniestudio.api.shared.queue.RabbitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PlaybackServiceImplTest {

    @Mock ContentRepository contentRepo;
    @Mock SubscriptionService subscriptionService;
    @Mock VideoAssetRepository videoAssetRepo;
    @Mock WatchProgressRepository watchProgressRepo;
    @Mock EpisodeRepository episodeRepo;
    @Mock SeasonRepository seasonRepo;
    @Mock RabbitTemplate rabbitTemplate;
    @Mock AppProperties appProperties;
    @Mock WatchHistoryRepository watchHistoryRepo;

    @InjectMocks PlaybackServiceImpl service;

    private final UUID userId = UUID.randomUUID();
    private final UUID contentId = UUID.randomUUID();

    private ProgressRequest request(int progressSeconds, int durationSeconds) {
        ProgressRequest req = new ProgressRequest();
        req.setContentId(contentId);
        req.setProgressSeconds(progressSeconds);
        req.setDurationSeconds(durationSeconds);
        return req;
    }

    @SuppressWarnings("unchecked")
    private long capturedDelta() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(rabbitTemplate).convertAndSend(eq(RabbitConfig.QUEUE_ANALYTICS_INGEST), captor.capture());
        return (long) captor.getValue().get("watchedDeltaSeconds");
    }

    private WatchProgress existingProgressAt(int progressSeconds) {
        WatchProgress existing = new WatchProgress();
        existing.setUserId(userId);
        existing.setContentId(contentId);
        existing.setProgressSeconds(progressSeconds);
        return existing;
    }

    @Test
    void brandNewProgress_firstHeartbeat_deltaEqualsProgress() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.empty());
        when(watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, contentId)).thenReturn(Optional.empty());

        service.recordProgress(userId, request(10, 7200));

        assertThat(capturedDelta()).isEqualTo(10L);
    }

    @Test
    void normalHeartbeat_withinCap_deltaEqualsRawDelta() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.of(existingProgressAt(100)));
        when(watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, contentId)).thenReturn(Optional.empty());

        service.recordProgress(userId, request(115, 7200));

        assertThat(capturedDelta()).isEqualTo(15L);
    }

    @Test
    void backwardSeek_negativeRawDelta_flooredToZero() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.of(existingProgressAt(100)));
        when(watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, contentId)).thenReturn(Optional.empty());

        service.recordProgress(userId, request(50, 7200));

        assertThat(capturedDelta()).isEqualTo(0L);
    }

    @Test
    void forwardSeek_largeRawDelta_cappedAt30() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.of(existingProgressAt(100)));
        when(watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, contentId)).thenReturn(Optional.empty());

        service.recordProgress(userId, request(500, 7200));

        assertThat(capturedDelta()).isEqualTo(30L);
    }

    // ── Teardown-artifact guard ──────────────────────────────────────────────
    // Regression coverage for the HLSPlayer bug where hls.js's media-detach cleanup reset
    // video.currentTime to 0 right before the final "on unmount" progress report read it,
    // silently overwriting a real resume position with 0 on every clean in-app navigation
    // away from the watch page. The frontend ordering is now fixed (HLSPlayer.tsx), but this
    // guard is a backend safety net against the same class of bug recurring from any other
    // client-side path.

    @Test
    void suspiciousZeroAfterSignificantProgress_isDroppedNotSaved() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.of(existingProgressAt(500)));

        service.recordProgress(userId, request(0, 7200));

        verify(watchProgressRepo, never()).save(any());
        verifyNoInteractions(watchHistoryRepo, rabbitTemplate);
    }

    @Test
    void zeroFromLowExistingProgress_isSavedNormally() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.of(existingProgressAt(5)));
        when(watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, contentId)).thenReturn(Optional.empty());

        service.recordProgress(userId, request(0, 7200));

        verify(watchProgressRepo).save(any());
        assertThat(capturedDelta()).isEqualTo(0L);
    }

    @Test
    void zeroOnBrandNewProgress_isSavedNormally() {
        when(watchProgressRepo.findMovieProgress(userId, contentId)).thenReturn(Optional.empty());
        when(watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, contentId)).thenReturn(Optional.empty());

        service.recordProgress(userId, request(0, 7200));

        verify(watchProgressRepo).save(any());
        assertThat(capturedDelta()).isEqualTo(0L);
    }
}