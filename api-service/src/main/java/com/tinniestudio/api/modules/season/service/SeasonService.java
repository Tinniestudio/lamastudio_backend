package com.tinniestudio.api.modules.season.service;

import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.season.dto.CreateSeasonRequest;
import com.tinniestudio.api.modules.season.dto.SeasonResponse;
import com.tinniestudio.api.modules.season.dto.UpdateSeasonRequest;
import com.tinniestudio.api.modules.season.repository.SeasonRepository;
import com.tinniestudio.api.shared.entity.Content;
import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.StructuralKind;
import com.tinniestudio.api.shared.entity.Season;
import com.tinniestudio.api.shared.queue.RabbitConfig;
import com.tinniestudio.api.shared.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class SeasonService {

    private final SeasonRepository seasonRepository;
    private final ContentRepository contentRepository;
    private final RabbitTemplate rabbitTemplate;

    @Transactional(readOnly = true)
    public List<SeasonResponse> listByContent(UUID contentId) {
        Content content = contentRepository.findById(contentId)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + contentId));
        if (content.getStatus() != ContentStatus.PUBLISHED) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + contentId);
        }
        return seasonRepository.findByContentIdOrderBySeasonNumberAsc(contentId)
                .stream().map(SeasonResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public SeasonResponse getById(UUID contentId, UUID id) {
        Season season = seasonRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id));
        if (!season.getContent().getId().equals(contentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id);
        }
        if (season.getContent().getStatus() != ContentStatus.PUBLISHED) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id);
        }
        return SeasonResponse.from(season);
    }

    @Transactional(readOnly = true)
    public List<SeasonResponse> listByContentForOwnerOrAdmin(UUID contentId, UserDetails principal) {
        Content content = contentRepository.findById(contentId)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + contentId));
        assertOwnedByCallerOrAdmin(content, principal);
        return seasonRepository.findByContentIdOrderBySeasonNumberAsc(contentId)
                .stream().map(SeasonResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public SeasonResponse getByIdForOwnerOrAdmin(UUID contentId, UUID id, UserDetails principal) {
        Season season = seasonRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id));
        if (!season.getContent().getId().equals(contentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id);
        }
        assertOwnedByCallerOrAdmin(season.getContent(), principal);
        return SeasonResponse.from(season);
    }

    @Transactional
    public SeasonResponse create(UUID contentId, CreateSeasonRequest req, UserDetails principal) {
        Content content = contentRepository.findById(contentId)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + contentId));
        assertOwnedByCallerOrAdmin(content, principal);
        if (content.getContentType().getStructuralKind() != StructuralKind.MULTI_EPISODE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Cannot add seasons to content whose type is not multi-episode: "
                            + content.getContentType().getName());
        }

        int seasonNumber;
        if (req.seasonNumber() != null) {
            if (seasonRepository.existsByContentIdAndSeasonNumber(contentId, req.seasonNumber())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Season number " + req.seasonNumber() + " already exists for this content");
            }
            seasonNumber = req.seasonNumber();
        } else {
            seasonNumber = seasonRepository.findMaxSeasonNumberByContentId(contentId).orElse(0) + 1;
        }

        Season season = new Season();
        season.setContent(content);
        season.setSeasonNumber(seasonNumber);
        season.setTitle(req.title());
        season.setDescription(req.description());
        season.setReleaseDate(req.releaseDate());
        season.setPosterUrl(req.posterUrl());
        season.setThumbnailUrl(req.thumbnailUrl());
        try {
            // saveAndFlush: see ContentService.create for why plain save() doesn't reliably
            // surface the constraint violation inside this try/catch.
            Season saved = seasonRepository.saveAndFlush(season);
            if (content.getStatus() == ContentStatus.PUBLISHED) {
                publishEpisodePublishedBroadcast(content, saved);
            }
            return SeasonResponse.from(saved);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Season number " + seasonNumber + " already exists for this content");
        }
    }

    /**
     * Best-effort: a queue publish failure must never fail the admin's create
     * action itself.
     * Fires only when the parent is already PUBLISHED a season/episode added to a
     * title that
     * isn't published yet is covered by the whole-title CONTENT_PUBLISHED broadcast
     * once that
     * title itself publishes, not here.
     *
     * {@code dedupId} is the newly created season's own id, not the parent
     * content's the
     * consumer's idempotency lock is keyed on this, not on {@code referenceId}
     * (which stays the
     * content id, for the notification's deep-link target). Using the content id
     * for both would
     * collapse multiple seasons/episodes added to the same already-live show within
     * the lock's
     * TTL into a single delivered notification, silently dropping the rest as
     * "duplicates."
     */
    private void publishEpisodePublishedBroadcast(Content content, Season season) {
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_NOTIFICATIONS, Map.of(
                    "type", "EPISODE_PUBLISHED",
                    "contentTitle", content.getTitle(),
                    "referenceType", "CONTENT",
                    "referenceId", content.getId().toString(),
                    "dedupId", season.getId().toString()));
        } catch (Exception e) {
            log.warn("EPISODE_PUBLISHED broadcast publish failed (non-critical): {}", e.getMessage());
        }
    }

    @Transactional
    public SeasonResponse update(UUID contentId, UUID id, UpdateSeasonRequest req, UserDetails principal) {
        Season season = seasonRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id));
        if (!season.getContent().getId().equals(contentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id);
        }
        assertOwnedByCallerOrAdmin(season.getContent(), principal);
        if (req.title() != null)
            season.setTitle(req.title());
        if (req.description() != null)
            season.setDescription(req.description());
        if (req.releaseDate() != null)
            season.setReleaseDate(req.releaseDate());
        if (req.posterUrl() != null)
            season.setPosterUrl(req.posterUrl());
        if (req.thumbnailUrl() != null)
            season.setThumbnailUrl(req.thumbnailUrl());
        return SeasonResponse.from(seasonRepository.save(season));
    }

    @Transactional
    public void delete(UUID contentId, UUID id) {
        // Delete stays ADMIN-only at the controller
        // (@PreAuthorize("hasRole('ADMIN')")), so no
        // ownership check needed here every caller who reaches this is already an
        // admin.
        Season season = seasonRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id));
        if (!season.getContent().getId().equals(contentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Season not found: " + id);
        }
        seasonRepository.delete(season);
    }

    /**
     * 404 (not 403) on a content the caller doesn't own same enumeration-safe
     * pattern as
     * {@code AdminContentController.assertOwnedByCallerOrAdmin} and
     * {@code PartnerServiceImpl.assertOwnedByPartner}. Admins bypass entirely.
     */
    private void assertOwnedByCallerOrAdmin(Content content, UserDetails principal) {
        if (CurrentUser.isAdmin(principal)) {
            return;
        }
        UUID callerId = CurrentUser.id(principal);
        if (!callerId.equals(content.getCreatedBy())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + content.getId());
        }
    }
}
