package com.tinniestudio.api.shared.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
// use project Category entity (same package)
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;

import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.MainCategory;
import com.tinniestudio.api.shared.entity.DomainEnums.MaturityRating;

@Entity
@Table(name = "contents", indexes = {
        @Index(name = "idx_content_content_type_id", columnList = "content_type_id"),
        @Index(name = "idx_content_status", columnList = "status"),
        @Index(name = "idx_content_view_count", columnList = "view_count")
})
@Getter
@Setter
@NoArgsConstructor
public class Content extends BaseEntity {

    @Column(nullable = false)
    private String title;

    /**
     * Trigger-generated (V18, trg_content_slug) slugify(title), globally unique.
     * Never set from
     * Java: insertable/updatable are false so Hibernate never writes it, and
     * {@code @Generated}
     * makes Hibernate re-select the trigger-computed value after insert/update.
     */
    @Generated(event = { EventType.INSERT, EventType.UPDATE })
    @Column(nullable = false, unique = true, insertable = false, updatable = false)
    private String slug;

    @Column(columnDefinition = "TEXT")
    private String description;

    private String shortDescription;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "content_type_id", nullable = false)
    private ContentType contentType;

    @Enumerated(EnumType.STRING)
    @Column(name = "main_category", nullable = false)
    private MainCategory mainCategory;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ContentStatus status;

    /**
     * Set when an admin rejects content (REVIEW -> REJECTED, see
     * ContentService.transitionStatus);
     * cleared on any transition out of REJECTED (e.g. re-editing back to DRAFT) so
     * a stale reason
     * never lingers past the round of feedback it was written for. Mirrors
     * PartnerApplication.rejectionReason's role for applications.
     */
    @Column(columnDefinition = "TEXT")
    private String rejectionReason;

    private LocalDate releaseDate;

    private String language;

    private String country;

    @Column(nullable = false)
    private Boolean featured = false;

    private String posterUrl;

    private String thumbnailUrl;

    @Column(nullable = false)
    private UUID createdBy;

    private Instant publishedAt;

    @Column(nullable = false)
    private Long viewCount = 0L;

    @Column(nullable = false)
    private Long watchTimeSeconds = 0L;

    @Column(nullable = false)
    private Boolean comingSoon = false;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MaturityRating maturityRating = MaturityRating.NOT_RATED;

    @Column(nullable = false, precision = 3, scale = 2)
    private java.math.BigDecimal averageRating = java.math.BigDecimal.ZERO;

    @Column(nullable = false)
    private Integer reviewCount = 0;

    private Integer durationSeconds;

    @ManyToMany
    @JoinTable(name = "content_categories", joinColumns = @JoinColumn(name = "content_id"), inverseJoinColumns = @JoinColumn(name = "category_id"))
    private Set<Category> categories = new HashSet<>();

    @OneToMany(mappedBy = "content", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<Season> seasons = new ArrayList<>();

    @OneToMany(mappedBy = "content", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<VideoAsset> videoAssets = new ArrayList<>();

    /**
     * Soft-delete timestamp. Null means not deleted. Mirrors User.deletedAt
     * moderation delete
     * must be recoverable, so this is set (and status moved to
     * ContentStatus.DELETED) instead of
     * removing the row, which would otherwise cascade-destroy the entire
     * seasons/episodes/
     * video_assets/variants/subtitles tree via orphanRemoval + ON DELETE CASCADE.
     */
    private Instant deletedAt;

    public void softDelete() {
        this.deletedAt = Instant.now();
        this.status = ContentStatus.DELETED;
    }
}
