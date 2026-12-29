package com.tinniestudio.api.modules.playback.service;

import com.tinniestudio.api.modules.billing.dto.SubscriptionStatusResponse;
import com.tinniestudio.api.modules.billing.service.SubscriptionService;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.episode.repository.EpisodeRepository;
import com.tinniestudio.api.modules.library.repository.WatchHistoryRepository;
import com.tinniestudio.api.modules.playback.dto.*;
import com.tinniestudio.api.modules.playback.repository.WatchProgressRepository;
import com.tinniestudio.api.modules.upload.repository.VideoAssetRepository;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.entity.*;
import com.tinniestudio.api.shared.entity.DomainEnums.*;
import com.tinniestudio.api.shared.queue.RabbitConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;

@Slf4j
@Service
@RequiredArgsConstructor
public class PlaybackServiceImpl implements PlaybackService {

    private final ContentRepository contentRepo;
    private final SubscriptionService subscriptionService;
    private final VideoAssetRepository videoAssetRepo;
    private final WatchProgressRepository watchProgressRepo;
    private final EpisodeRepository episodeRepo;
    private final com.tinniestudio.api.modules.season.repository.SeasonRepository seasonRepo;
    private final RabbitTemplate rabbitTemplate;
    private final AppProperties appProperties;
    private final WatchHistoryRepository watchHistoryRepo;

    // -------------------------------------------------------------------------
    // Access check
    // -------------------------------------------------------------------------

    @Override
    public AccessCheckResponse checkAccess(UserDetails principal, UUID contentId) {
        Content content = contentRepo.findById(contentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found"));

        if (content.getStatus() != ContentStatus.PUBLISHED) {
            return AccessCheckResponse.denied("CONTENT_NOT_PUBLISHED");
        }

        // Admins bypass the subscription requirement (routine QA/ops verifying a
        // newly
        // published title actually plays) but not the PUBLISHED check above;
        // unpublished
        // preview goes through the admin content endpoints, not this public playback
        // path.
        if (com.tinniestudio.api.shared.security.CurrentUser.isAdmin(principal)) {
            return AccessCheckResponse.granted();
        }

        // Delegate to SubscriptionService's getSubscriptionStatus the single source
        // of truth
        // for access, since it accounts for payment setup, past-due, and period
        // expiration.
        // The raw UserSubscription.status column alone is NOT reliable: it is never
        // flipped to
        // EXPIRED when the paid-through period lapses, so checking it directly here
        // previously
        // let users with a stale ACTIVE status keep watching after their access should
        // have
        // been revoked.
        UUID userId = com.tinniestudio.api.shared.security.CurrentUser.id(principal);
        SubscriptionStatusResponse status = subscriptionService.getSubscriptionStatus(userId);

        if (!status.isHasAccess()) {
            return AccessCheckResponse.denied(status.getBlockReason());
        }

        return AccessCheckResponse.granted();
    }

    // -------------------------------------------------------------------------
    // Movie manifest
    // -------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public PlaybackManifestResponse getContentManifest(UserDetails principal, UUID contentId) {
        AccessCheckResponse access = checkAccess(principal, contentId);
        if (!access.isHasAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, access.getReason());
        }
        UUID userId = com.tinniestudio.api.shared.security.CurrentUser.id(principal);

        VideoAsset asset = videoAssetRepo
                .findByContent_IdAndAssetTypeAndIsActiveTrue(contentId, VideoAssetType.MAIN_VIDEO)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No ready video asset"));

        Integer resumeAt = watchProgressRepo.findMovieProgress(userId, contentId)
                .map(WatchProgress::getProgressSeconds)
                .orElse(null);

        // Best-effort: publish VIEW_EVENT so the analytics consumer can increment
        // counters
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_ANALYTICS_INGEST, Map.of(
                    "type", "VIEW_EVENT",
                    "userId", userId != null ? userId.toString() : "",
                    "contentId", contentId.toString()));
        } catch (Exception e) {
            log.warn("Analytics VIEW_EVENT publish failed (non-critical): {}", e.getMessage());
        }

        return buildManifestResponse(asset, resumeAt);
    }

    // -------------------------------------------------------------------------
    // Trailer manifest deliberately public: no auth, no checkAccess() call.
    // Trailers are promotional and must stay reachable by anonymous/free visitors.
    // -------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public PlaybackManifestResponse getTrailerManifest(UUID contentId) {
        Content content = contentRepo.findById(contentId)
                .filter(c -> c.getStatus() == ContentStatus.PUBLISHED)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + contentId));

        VideoAsset asset;
        try {
            asset = videoAssetRepo
                    .findByContent_IdAndSeasonIsNullAndEpisodeIsNullAndAssetTypeAndIsActiveTrue(contentId,
                            VideoAssetType.TRAILER)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No trailer available"));
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException e) {
            // Defense in depth: scoped queries should make this impossible, but if data
            // drift
            // ever produces more than one active row at a level, fail closed to the same
            // "no trailer" 404 a viewer already expects, never a 500.
            log.warn("Multiple active TRAILER assets found for content {}  treating as unavailable", contentId);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No trailer available");
        }

        return buildManifestResponse(asset, null);
    }

    // -------------------------------------------------------------------------
    // Season trailer manifest deliberately public: no auth, no checkAccess()
    // call.
    // -------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public PlaybackManifestResponse getSeasonTrailerManifest(UUID seasonId) {
        Season season = seasonRepo.findById(seasonId)
                .filter(s -> s.getContent().getStatus() == ContentStatus.PUBLISHED)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + seasonId));

        VideoAsset asset;
        try {
            asset = videoAssetRepo
                    .findBySeason_IdAndAssetTypeAndIsActiveTrue(seasonId, VideoAssetType.TRAILER)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No trailer available"));
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException e) {
            log.warn("Multiple active TRAILER assets found for season {}  treating as unavailable", seasonId);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No trailer available");
        }

        return buildManifestResponse(asset, null);
    }

    // -------------------------------------------------------------------------
    // Episode trailer manifest deliberately public: no auth, no checkAccess()
    // call.
    // -------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public PlaybackManifestResponse getEpisodeTrailerManifest(UUID episodeId) {
        Episode episode = episodeRepo.findById(episodeId)
                .filter(e -> e.getSeason().getContent().getStatus() == ContentStatus.PUBLISHED)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Episode not found: " + episodeId));

        VideoAsset asset;
        try {
            asset = videoAssetRepo
                    .findByEpisode_IdAndAssetTypeAndIsActiveTrue(episodeId, VideoAssetType.TRAILER)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No trailer available"));
        } catch (org.springframework.dao.IncorrectResultSizeDataAccessException e) {
            log.warn("Multiple active TRAILER assets found for episode {}  treating as unavailable", episodeId);
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No trailer available");
        }

        return buildManifestResponse(asset, null);
    }

    // -------------------------------------------------------------------------
    // Episode manifest
    // -------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public PlaybackManifestResponse getEpisodeManifest(UserDetails principal, UUID episodeId) {
        Episode episode = episodeRepo.findById(episodeId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Episode not found"));

        UUID contentId = episode.getSeason().getContent().getId();

        AccessCheckResponse access = checkAccess(principal, contentId);
        if (!access.isHasAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, access.getReason());
        }
        UUID userId = com.tinniestudio.api.shared.security.CurrentUser.id(principal);

        VideoAsset asset = videoAssetRepo
                .findByEpisode_IdAndAssetTypeAndIsActiveTrue(episodeId, VideoAssetType.MAIN_VIDEO)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No ready video asset for episode"));

        Integer resumeAt = watchProgressRepo.findByUserIdAndEpisodeId(userId, episodeId)
                .map(WatchProgress::getProgressSeconds)
                .orElse(null);

        // Best-effort: publish VIEW_EVENT for the parent content
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_ANALYTICS_INGEST, Map.of(
                    "type", "VIEW_EVENT",
                    "userId", userId != null ? userId.toString() : "",
                    "contentId", contentId.toString()));
        } catch (Exception e) {
            log.warn("Analytics VIEW_EVENT publish failed (non-critical): {}", e.getMessage());
        }

        return buildManifestResponse(asset, resumeAt);
    }

    // -------------------------------------------------------------------------
    // Record progress
    // -------------------------------------------------------------------------

    @Override
    @Transactional
    public void recordProgress(UUID userId, ProgressRequest req) {
        if (req.getContentId() == null && req.getEpisodeId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "contentId or episodeId required");
        }
        if (req.getDurationSeconds() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "durationSeconds must be positive");
        }

        WatchProgress progress;
        if (req.getEpisodeId() != null) {
            progress = watchProgressRepo.findByUserIdAndEpisodeId(userId, req.getEpisodeId())
                    .orElseGet(() -> {
                        Episode ep = episodeRepo.findById(req.getEpisodeId())
                                .orElseThrow(
                                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Episode not found"));
                        WatchProgress w = new WatchProgress();
                        w.setUserId(userId);
                        w.setEpisodeId(req.getEpisodeId());
                        w.setContentId(ep.getSeason().getContent().getId()); // safe: @Transactional
                        return w;
                    });
        } else {
            progress = watchProgressRepo.findMovieProgress(userId, req.getContentId())
                    .orElseGet(() -> {
                        WatchProgress w = new WatchProgress();
                        w.setUserId(userId);
                        w.setContentId(req.getContentId());
                        return w;
                    });
        }

        // Watch-duration delta since the last heartbeat for this content/episode. The
        // client
        // (usePlaybackProgress.ts) reports absolute position every 15s, not elapsed
        // watch time,
        // so this is derived server-side: floor negative deltas (backward seeks never
        // subtract),
        // cap at 30s = 2x the 15s heartbeat interval (forward seeks don't get credited
        // as watched
        // time, while normal network/backgrounding jitter is tolerated). See the design
        // spec for
        // the accepted "15-30s of real watching is indistinguishable from a 15-30s
        // forward seek"
        // tradeoff.
        int oldProgressSeconds = progress.getProgressSeconds() != null ? progress.getProgressSeconds() : 0;

        // Defense in depth against a client-side bug reporting a stale/zeroed-out
        // position at
        // the exact moment of teardown (e.g. a media element detaching and resetting
        // currentTime to 0 right as the player unmounts) overwriting real, meaningfully
        // advanced progress. A report of exactly 0 is only trusted as a genuine "user
        // scrubbed
        // back to the very start" below this threshold past it, it's far more likely to
        // be
        // exactly this class of teardown artifact than a real interaction, so it's
        // dropped
        // (not persisted) rather than silently destroying a legitimate resume point. A
        // real
        // restart still recovers on the very next heartbeat once playback has advanced
        // past
        // this guard. See HLSPlayer.tsx's usePlaybackProgress ordering comment for the
        // frontend
        // bug this backstops.
        if (req.getProgressSeconds() == 0 && oldProgressSeconds > 10) {
            log.warn("Dropping suspicious progress reset to 0 for userId={}, contentId={}, episodeId={} " +
                    "(existing progressSeconds={})  likely a client teardown artifact, not a real rewind",
                    userId, req.getContentId(), req.getEpisodeId(), oldProgressSeconds);
            return;
        }

        long rawDelta = (long) req.getProgressSeconds() - oldProgressSeconds;
        long watchedDeltaSeconds = Math.max(0, Math.min(rawDelta, 30));

        progress.setProgressSeconds(req.getProgressSeconds());
        progress.setDurationSeconds(req.getDurationSeconds());
        progress.setDeviceType(req.getDeviceType());
        progress.setLastWatchedAt(Instant.now());

        BigDecimal percentage = BigDecimal.valueOf(req.getProgressSeconds())
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(req.getDurationSeconds()), 2, RoundingMode.HALF_UP);
        progress.setCompletionPercentage(percentage);
        progress.setCompleted(percentage.compareTo(BigDecimal.valueOf(90)) >= 0);

        watchProgressRepo.save(progress);

        // Upsert watch history (one row per content/episode per user)
        WatchHistory historyEntry = (req.getEpisodeId() != null
                ? watchHistoryRepo.findByUserIdAndEpisodeId(userId, req.getEpisodeId())
                : watchHistoryRepo.findByUserIdAndContentIdAndEpisodeIdIsNull(userId, progress.getContentId()))
                .orElseGet(WatchHistory::new);

        historyEntry.setUserId(userId);
        historyEntry.setContentId(progress.getContentId());
        historyEntry.setEpisodeId(req.getEpisodeId());
        historyEntry.setProgressSeconds(req.getProgressSeconds());
        historyEntry.setDurationSeconds(req.getDurationSeconds());
        historyEntry.setDeviceType(req.getDeviceType());
        historyEntry.setWatchedAt(Instant.now());
        watchHistoryRepo.save(historyEntry);

        // Best-effort analytics publish
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_ANALYTICS_INGEST, Map.of(
                    "type", "PROGRESS_TRACKED",
                    "userId", userId.toString(),
                    "contentId", progress.getContentId() != null ? progress.getContentId().toString() : "",
                    "episodeId", req.getEpisodeId() != null ? req.getEpisodeId().toString() : "",
                    "progressSeconds", req.getProgressSeconds(),
                    "durationSeconds", req.getDurationSeconds(),
                    "watchedDeltaSeconds", watchedDeltaSeconds));
        } catch (Exception e) {
            log.warn("Analytics publish failed (non-critical): {}", e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Continue watching
    // -------------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public List<ContinueWatchingItem> getContinueWatching(UUID userId) {
        List<WatchProgress> progresses = watchProgressRepo
                .findByUserIdAndCompletedFalseOrderByLastWatchedAtDesc(userId, PageRequest.of(0, 20));

        Set<UUID> contentIds = progresses.stream()
                .filter(p -> p.getContentId() != null && p.getEpisodeId() == null)
                .map(WatchProgress::getContentId)
                .collect(Collectors.toSet());

        Set<UUID> episodeIds = progresses.stream()
                .filter(p -> p.getEpisodeId() != null)
                .map(WatchProgress::getEpisodeId)
                .collect(Collectors.toSet());

        Map<UUID, Content> contentMap = contentRepo.findAllById(contentIds).stream()
                .collect(Collectors.toMap(Content::getId, c -> c));
        Map<UUID, Episode> episodeMap = episodeRepo.findAllById(episodeIds).stream()
                .collect(Collectors.toMap(Episode::getId, e -> e));

        return progresses.stream()
                .map(p -> {
                    String title;
                    String thumbnailUrl;
                    String contentSlug;
                    if (p.getEpisodeId() != null) {
                        Episode ep = episodeMap.get(p.getEpisodeId());
                        title = ep != null ? ep.getTitle() : "Unknown Episode";
                        thumbnailUrl = ep != null ? ep.getThumbnailUrl() : null;
                        contentSlug = ep != null ? ep.getSeason().getContent().getSlug() : null;
                    } else {
                        Content c = contentMap.get(p.getContentId());
                        title = c != null ? c.getTitle() : "Unknown Content";
                        thumbnailUrl = c != null ? c.getThumbnailUrl() : null;
                        contentSlug = c != null ? c.getSlug() : null;
                    }
                    return new ContinueWatchingItem(
                            p.getContentId(),
                            p.getEpisodeId(),
                            title,
                            thumbnailUrl,
                            contentSlug,
                            p.getProgressSeconds() != null ? p.getProgressSeconds() : 0,
                            p.getDurationSeconds() != null ? p.getDurationSeconds() : 0,
                            p.getCompletionPercentage(),
                            p.getLastWatchedAt());
                })
                .toList();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private PlaybackManifestResponse buildManifestResponse(VideoAsset asset, Integer resumeAt) {
        String manifestUrl = appProperties.getCdn().getBaseUrl() + "/" + asset.getManifestUrl();

        List<SubtitleDto> subtitles = asset.getSubtitles().stream()
                .map(s -> new SubtitleDto(
                        s.getLanguageCode(),
                        s.getLabel(),
                        s.getFileUrl(),
                        Boolean.TRUE.equals(s.getIsDefault()) // Boolean field: getIsDefault()
                ))
                .toList();

        return new PlaybackManifestResponse(manifestUrl, subtitles, resumeAt, asset.getDurationSeconds());
    }
}
