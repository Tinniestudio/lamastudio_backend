package com.tinniestudio.api.modules.content.service;

import com.tinniestudio.api.modules.category.repository.CategoryRepository;
import com.tinniestudio.api.modules.content.dto.ContentResponse;
import com.tinniestudio.api.modules.content.dto.ContentSummaryResponse;
import com.tinniestudio.api.modules.content.dto.CreateContentRequest;
import com.tinniestudio.api.modules.content.dto.UpdateContentRequest;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.content.repository.ContentSpecifications;
import com.tinniestudio.api.shared.entity.Content;
import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.MainCategory;
import com.tinniestudio.api.shared.entity.DomainEnums.MaturityRating;
import com.tinniestudio.api.shared.queue.RabbitConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ContentService {

    private final ContentRepository contentRepository;
    private final CategoryRepository categoryRepository;
    private final com.tinniestudio.api.modules.contenttype.repository.ContentTypeRepository contentTypeRepository;
    private final RabbitTemplate rabbitTemplate;

    /**
     * ContentSpecifications.hasCategories() adds one INNER JOIN per slug, so an
     * unbounded
     * comma-separated "category" param is a cheap way to force an expensive query
     * cap it.
     */
    private static final int MAX_CATEGORY_SLUGS = 10;

    @Transactional(readOnly = true)
    public Page<ContentSummaryResponse> list(
            String typeSlug, String category,
            MaturityRating maturityRating, Boolean comingSoon,
            String mainCategorySlug,
            Pageable pageable) {

        List<String> categorySlugs = splitCategorySlugs(category);
        MainCategory mainCategory = parseMainCategoryOrThrow(mainCategorySlug);

        Specification<Content> spec = ContentSpecifications.isPublished()
                .and(ContentSpecifications.hasType(typeSlug))
                .and(ContentSpecifications.hasCategories(categorySlugs))
                .and(ContentSpecifications.hasMaturityRating(maturityRating))
                .and(ContentSpecifications.isComingSoon(comingSoon))
                .and(ContentSpecifications.hasMainCategory(mainCategory));

        return contentRepository.findAll(spec, pageable).map(ContentSummaryResponse::from);
    }

    /**
     * Optional filter null/blank slug means "all main categories"; an unrecognized
     * non-null slug is a 400.
     */
    private MainCategory parseMainCategoryOrThrow(String mainCategorySlug) {
        if (mainCategorySlug == null || mainCategorySlug.isBlank())
            return null;
        try {
            return MainCategory.fromSlug(mainCategorySlug);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * Required field @NotBlank on CreateContentRequest guarantees
     * non-null/non-blank by the time this runs.
     */
    private MainCategory requireMainCategory(String mainCategorySlug) {
        try {
            return MainCategory.fromSlug(mainCategorySlug);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * "category" is a comma-separated list of slugs, AND-matched (Multi-Category
     * Content
     * Filtering spec). A single slug with no comma behaves exactly as before this
     * is fully
     * backward compatible, no new query param name. Rejects more than
     * MAX_CATEGORY_SLUGS with
     * a 400 (see the field's javadoc for why).
     */
    private List<String> splitCategorySlugs(String category) {
        if (category == null || category.isBlank())
            return List.of();
        List<String> slugs = java.util.Arrays.stream(category.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (slugs.size() > MAX_CATEGORY_SLUGS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Too many category filters (max " + MAX_CATEGORY_SLUGS + ")");
        }
        return slugs;
    }

    @Cacheable(value = "content-detail", key = "#slug")
    @Transactional(readOnly = true)
    public ContentResponse getBySlug(String slug) {
        return contentRepository.findBySlug(slug)
                .filter(this::isPubliclyVisible)
                .map(ContentResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + slug));
    }

    @Cacheable(value = "content-detail", key = "#id")
    @Transactional(readOnly = true)
    public ContentResponse getById(UUID id) {
        return contentRepository.findById(id)
                .filter(this::isPubliclyVisible)
                .map(ContentResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + id));
    }

    /**
     * Only PUBLISHED content is visible through the public, unauthenticated content
     * endpoints.
     * DRAFT/REVIEW/PROCESSING/REJECTED/ARCHIVED content is only reachable via the
     * admin/partner
     * endpoints, which are role-gated separately.
     */
    public boolean isPubliclyVisible(Content content) {
        return content.getStatus() == ContentStatus.PUBLISHED;
    }

    /**
     * Records a view event for a content item, published to the same
     * analytics.ingest
     * queue consumed by AnalyticsConsumer/AnalyticsEventProcessor. Unlike playback
     * manifest
     * generation (which requires auth for subscription/capability checks), this is
     * a
     * lightweight, genuinely public "beacon" endpoint {@code userId} is null for
     * unauthenticated callers, which is by design (Batch 16 #7: anonymous views are
     * tracked with userId=null for better analysis). Best-effort: publish failures
     * never
     * fail the request.
     */
    @Transactional(readOnly = true)
    public void recordView(UUID id, UUID userId) {
        Content content = contentRepository.findById(id)
                .filter(this::isPubliclyVisible)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + id));
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_ANALYTICS_INGEST, Map.of(
                    "type", "VIEW_EVENT",
                    "userId", userId != null ? userId.toString() : "",
                    "contentId", content.getId().toString()));
        } catch (Exception e) {
            log.warn("Analytics VIEW_EVENT publish failed (non-critical): {}", e.getMessage());
        }
    }

    @Transactional
    @CacheEvict(value = { "content-list", "content-detail", "discover" }, allEntries = true)
    public ContentResponse create(CreateContentRequest req, UUID createdBy) {
        Content content = new Content();
        content.setTitle(req.title());
        content.setContentType(contentTypeRepository.findById(req.contentTypeId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Unknown contentTypeId: " + req.contentTypeId())));
        content.setStatus(ContentStatus.DRAFT);
        content.setMainCategory(requireMainCategory(req.mainCategory()));
        content.setMaturityRating(req.maturityRating() != null ? req.maturityRating() : MaturityRating.NOT_RATED);
        content.setDescription(req.description());
        content.setShortDescription(req.shortDescription());
        content.setReleaseDate(req.releaseDate());
        content.setComingSoon(req.comingSoon() != null ? req.comingSoon() : false);
        content.setDurationSeconds(req.durationSeconds());
        content.setCreatedBy(createdBy);
        content.setViewCount(0L);
        content.setFeatured(false);
        if (req.categoryIds() != null && !req.categoryIds().isEmpty()) {
            content.setCategories(new HashSet<>(categoryRepository.findAllById(req.categoryIds())));
        }
        try {
            // saveAndFlush, not save: a UUID-generated id means Hibernate defers the INSERT
            // to
            // commit time, so the slug-uniqueness violation would otherwise surface after
            // this
            // try/catch has already returned, producing a raw 500 instead of this 409.
            return ContentResponse.from(contentRepository.saveAndFlush(content));
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Content title conflict  slug already exists");
        }
    }

    @Transactional
    @CacheEvict(value = { "content-list", "content-detail", "discover" }, allEntries = true)
    public ContentResponse update(UUID id, UpdateContentRequest req) {
        Content content = contentRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + id));
        if (req.title() != null)
            content.setTitle(req.title());
        if (req.description() != null)
            content.setDescription(req.description());
        if (req.shortDescription() != null)
            content.setShortDescription(req.shortDescription());
        if (req.maturityRating() != null)
            content.setMaturityRating(req.maturityRating());
        if (req.releaseDate() != null)
            content.setReleaseDate(req.releaseDate());
        if (req.language() != null)
            content.setLanguage(req.language());
        if (req.country() != null)
            content.setCountry(req.country());
        if (req.comingSoon() != null)
            content.setComingSoon(req.comingSoon());
        if (req.durationSeconds() != null)
            content.setDurationSeconds(req.durationSeconds());
        if (req.posterUrl() != null)
            content.setPosterUrl(req.posterUrl());
        if (req.thumbnailUrl() != null)
            content.setThumbnailUrl(req.thumbnailUrl());
        if (req.categoryIds() != null) {
            content.setCategories(new HashSet<>(categoryRepository.findAllById(req.categoryIds())));
        }
        if (req.mainCategory() != null) {
            content.setMainCategory(requireMainCategory(req.mainCategory()));
        }
        return ContentResponse.from(contentRepository.save(content));
    }

    /**
     * Moderation delete is a soft-delete: the row (and its
     * season/episode/video-asset tree) stays
     * in the DB with status flipped to DELETED, so it can be recovered later
     * instead of being
     * irreversibly destroyed by the cascade on Content.seasons/videoAssets.
     */
    @Transactional
    @CacheEvict(value = { "content-list", "content-detail", "discover" }, allEntries = true)
    public void delete(UUID id) {
        Content content = contentRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + id));
        content.softDelete();
        contentRepository.save(content);
    }

    /**
     * @param rejectionReason only meaningful when targetStatus is REJECTED pass
     *                        null for every
     *                        other transition. Any transition OUT of REJECTED
     *                        clears a previously
     *                        set reason, so a stale explanation never lingers past
     *                        the round of
     *                        feedback it was written for.
     */
    @Transactional
    @CacheEvict(value = { "content-list", "content-detail", "discover" }, allEntries = true)
    public ContentResponse transitionStatus(UUID id, ContentStatus targetStatus, String rejectionReason) {
        Content content = contentRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + id));
        validateTransition(content.getStatus(), targetStatus);
        content.setStatus(targetStatus);
        if (targetStatus == ContentStatus.PUBLISHED && content.getPublishedAt() == null) {
            content.setPublishedAt(Instant.now());
        }
        content.setRejectionReason(targetStatus == ContentStatus.REJECTED ? rejectionReason : null);
        ContentResponse response = ContentResponse.from(contentRepository.save(content));
        if (targetStatus == ContentStatus.PUBLISHED) {
            publishContentPublishedBroadcast(content);
        }
        return response;
    }

    /**
     * Best-effort: a queue publish failure must never fail the admin's publish
     * action itself,
     * same non-critical-failure handling as recordView's analytics publish in this
     * class though
     * unlike that method (readOnly), this is a real write, so this is also an
     * irrevocable side
     * effect that happens after the save, not before.
     *
     * {@code dedupId} equals {@code referenceId} here a content can only ever
     * transition to
     * PUBLISHED once (enforced by validateTransition's state machine), so the
     * consumer's
     * idempotency lock keying on the content id is correct for this event type.
     * Contrast with
     * EPISODE_PUBLISHED (SeasonService/EpisodeService), where dedupId must be the
     * season's/
     * episode's own id instead, since multiple of those can be added to the same
     * already-live
     * show.
     */
    private void publishContentPublishedBroadcast(Content content) {
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_NOTIFICATIONS, Map.of(
                    "type", "CONTENT_PUBLISHED",
                    "contentTitle", content.getTitle(),
                    "referenceType", "CONTENT",
                    "referenceId", content.getId().toString(),
                    "dedupId", content.getId().toString()));
        } catch (Exception e) {
            log.warn("CONTENT_PUBLISHED broadcast publish failed (non-critical): {}", e.getMessage());
        }
    }

    @Transactional
    @CacheEvict(value = { "content-list", "content-detail", "discover" }, allEntries = true)
    public ContentResponse toggleFeatured(UUID id) {
        Content content = contentRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + id));
        content.setFeatured(!content.getFeatured());
        return ContentResponse.from(contentRepository.save(content));
    }

    private void validateTransition(ContentStatus current, ContentStatus target) {
        boolean valid = switch (current) {
            case DRAFT -> target == ContentStatus.REVIEW || target == ContentStatus.ARCHIVED;
            case REVIEW -> target == ContentStatus.PROCESSING || target == ContentStatus.REJECTED
                    || target == ContentStatus.ARCHIVED;
            case PROCESSING -> target == ContentStatus.PUBLISHED || target == ContentStatus.ARCHIVED;
            // REVIEW is included so a partner can resubmit rejected content directly (the
            // only
            // partner-facing transition action, AdminContentController.submit(), always
            // targets
            // REVIEW without this, a rejected item had no reachable next state at all via
            // any
            // partner-accessible endpoint, since nothing exposes REJECTED -> DRAFT either).
            case REJECTED ->
                target == ContentStatus.DRAFT || target == ContentStatus.REVIEW || target == ContentStatus.ARCHIVED;
            case PUBLISHED -> target == ContentStatus.ARCHIVED;
            case ARCHIVED -> false;
            case DELETED -> false; // terminal only ContentService.delete() sets this, never transitionStatus()
        };
        if (!valid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Invalid status transition: " + current + " → " + target);
        }
    }
}
