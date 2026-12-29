package com.tinniestudio.api.modules.reviews.service;

import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.reviews.dto.CreateReviewRequest;
import com.tinniestudio.api.modules.reviews.dto.ReviewAuthorResponse;
import com.tinniestudio.api.modules.reviews.dto.ReviewResponse;
import com.tinniestudio.api.modules.reviews.dto.UpdateReviewRequest;
import com.tinniestudio.api.modules.reviews.dto.UpdateReviewStatusRequest;
import com.tinniestudio.api.modules.reviews.repository.ReviewRepository;
import com.tinniestudio.api.modules.user.repository.UserRepository;
import com.tinniestudio.api.shared.entity.ContentReview;
import com.tinniestudio.api.shared.entity.DomainEnums.ReviewStatus;
import com.tinniestudio.api.shared.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ReviewServiceImpl implements ReviewService {

    private final ReviewRepository reviewRepo;
    private final ContentRepository contentRepo;
    private final UserRepository userRepo;

    @Override
    @Transactional(readOnly = true)
    public Page<ReviewResponse> list(UUID contentId, Pageable pageable) {
        Page<ContentReview> reviews = reviewRepo
                .findByContentIdAndStatusOrderByCreatedAtDesc(contentId, ReviewStatus.APPROVED, pageable);

        List<UUID> userIds = reviews.getContent().stream()
                .map(ContentReview::getUserId)
                .distinct()
                .toList();
        Map<UUID, User> usersById = userRepo.findAllById(userIds).stream()
                .collect(Collectors.toMap(User::getId, u -> u));

        return reviews.map(r -> {
            User author = usersById.get(r.getUserId());
            return ReviewResponse.from(r, author != null ? ReviewAuthorResponse.from(author) : null);
        });
    }

    @Override
    @Transactional
    public ReviewResponse create(UUID userId, UUID contentId, CreateReviewRequest request) {
        // content_reviews.content_id has a FK to contents(id) reviewing a content id
        // that
        // doesn't exist previously fell straight through to the FK violation at flush
        // time,
        // which the catch-all handler turns into a raw 500. Check existence up front
        // for a
        // proper 404 instead.
        if (!contentRepo.existsById(contentId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Content not found: " + contentId);
        }
        if (reviewRepo.existsByUserIdAndContentId(userId, contentId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You have already reviewed this content");
        }

        ContentReview review = new ContentReview();
        review.setUserId(userId);
        review.setContentId(contentId);
        review.setRating(request.getRating());
        review.setBody(request.getBody());
        review.setStatus(ReviewStatus.APPROVED);

        try {
            // saveAndFlush: the proactive existsByUserIdAndContentId check above is racy
            // under
            // concurrent requests the DB-level uq_review_user_content constraint is the
            // real
            // guard. Plain save() defers the INSERT to commit time (UUID-generated id), so
            // a
            // violation would escape this try/catch as a raw 500 instead of the intended
            // 409.
            return ReviewResponse.from(reviewRepo.saveAndFlush(review));
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You have already reviewed this content");
        }
    }

    @Override
    @Transactional
    public ReviewResponse update(UUID userId, UUID reviewId, UpdateReviewRequest request) {
        ContentReview review = reviewRepo.findByIdAndUserId(reviewId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Review not found or not owned by user"));

        if (request.getRating() != null) {
            review.setRating(request.getRating());
        }
        if (request.getBody() != null) {
            review.setBody(request.getBody());
        }
        review.setStatus(ReviewStatus.PENDING);

        return ReviewResponse.from(reviewRepo.save(review));
    }

    @Override
    @Transactional
    public void delete(UUID userId, UUID reviewId) {
        ContentReview review = reviewRepo.findByIdAndUserId(reviewId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Review not found or not owned by user"));
        reviewRepo.delete(review);
    }

    @Override
    @Transactional
    public ReviewResponse moderateStatus(UUID reviewId, UpdateReviewStatusRequest request) {
        ContentReview review = reviewRepo.findById(reviewId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Review not found"));

        review.setStatus(request.getStatus());

        return ReviewResponse.from(reviewRepo.save(review));
    }

    @Override
    @Transactional(readOnly = true)
    public ReviewResponse getMine(UUID userId, UUID contentId) {
        return reviewRepo.findByUserIdAndContentId(userId, contentId)
                .map(ReviewResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "No review found for this content"));
    }
}
