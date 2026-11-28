# Watch Duration Tracking — Backend Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make `watch_time_seconds` a real, accurately-tracked number (not a dead always-zero column) at hour/day/week granularity, written through a Redis buffer instead of directly from every playback heartbeat, and expose it via new/extended endpoints for the partner dashboard.

**Architecture:** `PlaybackServiceImpl` computes a clamped watch-time delta per heartbeat and puts it on the existing `PROGRESS_TRACKED` RabbitMQ message. `AnalyticsConsumer` forwards non-zero deltas to `WatchTimeBufferService`, which does one Redis `INCRBY` per content id (no DB write on the hot path). A new `WatchTimeFlushJob` runs every 60s, atomically drains each buffered counter via a Lua `GET`+`DEL` script, and applies the result through `AnalyticsEventProcessor.processWatchTimeEvent` — one `@Transactional` method that updates the content's lifetime running total, today's daily rollup, and the current hour's rollup together. New read endpoints expose hourly data; existing daily/weekly/dashboard/content responses gain real watch-duration numbers.

**Tech Stack:** Spring Boot, Spring Data JPA (PostgreSQL, Flyway migrations), Spring Data Redis (`RedisTemplate<String, Object>`, already configured in `RedisConfig`), RabbitMQ (`spring-amqp`), JUnit 5 + Mockito + AssertJ, Testcontainers (Postgres) for repository-level tests.

**Spec:** `docs/superpowers/specs/2026-11-27-watch-duration-tracking-design.md`

**Companion plan:** a separate frontend plan for `tinniestudio-partner-web` will be written after this one, consuming the endpoints/fields this plan produces.

---

## File Structure

New files:
- `api-service/src/main/resources/db/migration/V63__add_watch_time_tracking.sql`
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/entity/ContentAnalyticsHourly.java`
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/entity/ContentAnalyticsHourlyId.java`
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsHourlyRepository.java`
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/ContentAnalyticsHourlyDto.java`
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/HourlyAnalyticsSummaryResponse.java`
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/WatchTimeBufferService.java`
- `api-service/src/main/java/com/tinniestudio/api/modules/jobs/WatchTimeFlushJob.java`
- Tests mirroring each of the above (listed per task below)

Modified files:
- `api-service/src/main/java/com/tinniestudio/api/shared/entity/Content.java` (new field)
- `api-service/src/main/java/com/tinniestudio/api/modules/content/repository/ContentRepository.java` (new queries)
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsDailyRepository.java` (new upsert)
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsEventProcessor.java` (new method)
- `api-service/src/main/java/com/tinniestudio/api/modules/playback/service/PlaybackServiceImpl.java` (clamp logic)
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/consumer/AnalyticsConsumer.java` (wiring)
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/AnalyticsSummaryResponse.java`, `WeeklyAnalyticsSummaryResponse.java` (new field)
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsService.java`, `AnalyticsServiceImpl.java` (new methods, restructured totals)
- `api-service/src/main/java/com/tinniestudio/api/modules/analytics/controller/AnalyticsController.java` (new endpoints)
- `api-service/src/main/java/com/tinniestudio/api/modules/partner/dto/PartnerDashboardResponse.java`, `PartnerContentResponse.java` (new fields)
- `api-service/src/main/java/com/tinniestudio/api/modules/content/dto/ContentResponse.java` (new field)
- `api-service/src/main/java/com/tinniestudio/api/modules/partner/service/PartnerServiceImpl.java` (dashboard stat)
- `api-service/src/main/java/com/tinniestudio/api/modules/partner/controller/PartnerController.java` (new endpoint)

---

### Task 1: Migration — `contents.watch_time_seconds` column and `content_analytics_hourly` table

**Files:**
- Create: `api-service/src/main/resources/db/migration/V63__add_watch_time_tracking.sql`

- [ ] **Step 1: Write the migration**

```sql
-- V63__add_watch_time_tracking.sql
-- Watch Duration Tracking design (docs/superpowers/specs/2026-11-27-watch-duration-tracking-design.md).

-- Lifetime running total on the content itself, mirroring view_count's existing
-- incremented-on-write pattern.
ALTER TABLE contents ADD COLUMN IF NOT EXISTS watch_time_seconds BIGINT NOT NULL DEFAULT 0;

-- Hourly rollup. Watch-duration only (no views/completions/unique_viewers) — nothing in scope
-- needs hour-level resolution for those, and content_analytics_daily already covers them.
CREATE TABLE IF NOT EXISTS content_analytics_hourly (
    content_id          UUID        NOT NULL REFERENCES contents(id) ON DELETE CASCADE,
    hour_start           TIMESTAMPTZ NOT NULL,
    watch_time_seconds   BIGINT      NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (content_id, hour_start)
);

CREATE INDEX IF NOT EXISTS idx_analytics_hourly_content    ON content_analytics_hourly(content_id);
CREATE INDEX IF NOT EXISTS idx_analytics_hourly_hour_start ON content_analytics_hourly(hour_start DESC);
```

- [ ] **Step 2: Verify it applies cleanly**

There's no standalone test for a migration file in isolation — Task 2's repository test runs the full Flyway history (including this file) against a real Postgres container via Testcontainers, which is where a broken migration would surface. For now just confirm the SQL is valid:

Run: `cd api-service && ./gradlew compileJava` (this doesn't run migrations, but confirms the project still builds before moving on)
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 3: Commit**

```bash
git add api-service/src/main/resources/db/migration/V63__add_watch_time_tracking.sql
git commit -m "feat: add watch_time_seconds column and content_analytics_hourly table"
```

---

### Task 2: `ContentAnalyticsHourly` entity, id, repository

**Files:**
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/entity/ContentAnalyticsHourlyId.java`
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/entity/ContentAnalyticsHourly.java`
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsHourlyRepository.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsHourlyRepositoryTest.java`

- [ ] **Step 1: Write the failing repository test**

```java
package com.tinniestudio.api.modules.analytics.repository;

import com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourly;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.contenttype.repository.ContentTypeRepository;
import com.tinniestudio.api.shared.entity.Content;
import com.tinniestudio.api.shared.entity.ContentType;
import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.MainCategory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@ActiveProfiles("test")
class ContentAnalyticsHourlyRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("tinniestudio_analytics_hourly_test")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @Autowired private ContentAnalyticsHourlyRepository hourlyRepo;
    @Autowired private ContentRepository contentRepo;
    @Autowired private ContentTypeRepository contentTypeRepo;

    private UUID newContentId() {
        ContentType movieType = contentTypeRepo.findBySlug("movie")
                .orElseThrow(() -> new IllegalStateException("V53 seed row 'movie' not found"));
        Content content = new Content();
        content.setTitle("Hourly Repo Test " + System.nanoTime());
        content.setContentType(movieType);
        content.setStatus(ContentStatus.DRAFT);
        content.setMainCategory(MainCategory.MOVIES);
        content.setCreatedBy(UUID.randomUUID());
        return contentRepo.saveAndFlush(content).getId();
    }

    @Test
    void upsertWatchTimeEvent_insertsThenAccumulatesOnConflict() {
        UUID contentId = newContentId();
        Instant hourStart = Instant.now().truncatedTo(ChronoUnit.HOURS);

        hourlyRepo.upsertWatchTimeEvent(contentId, hourStart, 20L);
        hourlyRepo.upsertWatchTimeEvent(contentId, hourStart, 5L);

        List<ContentAnalyticsHourly> rows = hourlyRepo.findByContentIdAndHourStartBetweenOrderByHourStartAsc(
                contentId, hourStart.minusSeconds(1), hourStart.plusSeconds(1));

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getWatchTimeSeconds()).isEqualTo(25L);
    }

    @Test
    void findByContentIdInAndHourStartBetween_returnsRowsAcrossMultipleContentIds() {
        UUID contentA = newContentId();
        UUID contentB = newContentId();
        Instant hourStart = Instant.now().truncatedTo(ChronoUnit.HOURS);

        hourlyRepo.upsertWatchTimeEvent(contentA, hourStart, 10L);
        hourlyRepo.upsertWatchTimeEvent(contentB, hourStart, 7L);

        List<ContentAnalyticsHourly> rows = hourlyRepo.findByContentIdInAndHourStartBetweenOrderByHourStartAsc(
                List.of(contentA, contentB), hourStart.minusSeconds(1), hourStart.plusSeconds(1));

        assertThat(rows).hasSize(2);
    }
}
```

- [ ] **Step 2: Run the test to verify it fails to compile**

Run: `cd api-service && ./gradlew test --tests "*.ContentAnalyticsHourlyRepositoryTest"`
Expected: FAIL — compile error, `ContentAnalyticsHourlyRepository` does not exist

- [ ] **Step 3: Write the id class**

```java
package com.tinniestudio.api.modules.analytics.entity;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;
import lombok.*;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ContentAnalyticsHourlyId implements Serializable {
    private UUID contentId;
    private Instant hourStart;
}
```

- [ ] **Step 4: Write the entity**

```java
package com.tinniestudio.api.modules.analytics.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Hourly watch-duration rollup for a piece of content. Maps to content_analytics_hourly
 * (V63 migration). Watch duration only — see ContentAnalyticsDaily/Weekly for views/completions.
 */
@Entity
@Table(name = "content_analytics_hourly")
@IdClass(ContentAnalyticsHourlyId.class)
@Getter @Setter @NoArgsConstructor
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
```

- [ ] **Step 5: Write the repository**

```java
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

    /** Batch variant for a partner's whole content catalog — same rationale as the daily/weekly repos. */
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
```

- [ ] **Step 6: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.ContentAnalyticsHourlyRepositoryTest"`
Expected: PASS (2 tests)

- [ ] **Step 7: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/entity/ContentAnalyticsHourly.java \
        api-service/src/main/java/com/tinniestudio/api/modules/analytics/entity/ContentAnalyticsHourlyId.java \
        api-service/src/main/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsHourlyRepository.java \
        api-service/src/test/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsHourlyRepositoryTest.java
git commit -m "feat: add ContentAnalyticsHourly entity and repository"
```

---

### Task 3: `Content.watchTimeSeconds` running total + `ContentRepository` queries

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/shared/entity/Content.java:89-90`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/content/repository/ContentRepository.java:25-26,36-39`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/content/repository/ContentWatchTimeRepositoryTest.java`

- [ ] **Step 1: Write the failing repository test**

```java
package com.tinniestudio.api.modules.content.repository;

import com.tinniestudio.api.modules.contenttype.repository.ContentTypeRepository;
import com.tinniestudio.api.shared.entity.Content;
import com.tinniestudio.api.shared.entity.ContentType;
import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.MainCategory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@ActiveProfiles("test")
class ContentWatchTimeRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("tinniestudio_content_watch_time_test")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @Autowired private ContentRepository contentRepo;
    @Autowired private ContentTypeRepository contentTypeRepo;

    private Content newContent(UUID createdBy) {
        ContentType movieType = contentTypeRepo.findBySlug("movie")
                .orElseThrow(() -> new IllegalStateException("V53 seed row 'movie' not found"));
        Content content = new Content();
        content.setTitle("Watch Time Repo Test " + System.nanoTime());
        content.setContentType(movieType);
        content.setStatus(ContentStatus.DRAFT);
        content.setMainCategory(MainCategory.MOVIES);
        content.setCreatedBy(createdBy);
        return content;
    }

    @Test
    void incrementWatchTimeSeconds_addsToExistingTotal() {
        Content saved = contentRepo.saveAndFlush(newContent(UUID.randomUUID()));
        assertThat(saved.getWatchTimeSeconds()).isEqualTo(0L);

        contentRepo.incrementWatchTimeSeconds(saved.getId(), 42L);
        contentRepo.incrementWatchTimeSeconds(saved.getId(), 8L);

        Content reloaded = contentRepo.findById(saved.getId()).orElseThrow();
        assertThat(reloaded.getWatchTimeSeconds()).isEqualTo(50L);
    }

    @Test
    void sumWatchTimeSecondsByCreatedBy_sumsAcrossThatPartnersContentOnly() {
        UUID partnerA = UUID.randomUUID();
        UUID partnerB = UUID.randomUUID();
        Content a1 = contentRepo.saveAndFlush(newContent(partnerA));
        Content a2 = contentRepo.saveAndFlush(newContent(partnerA));
        Content b1 = contentRepo.saveAndFlush(newContent(partnerB));

        contentRepo.incrementWatchTimeSeconds(a1.getId(), 10L);
        contentRepo.incrementWatchTimeSeconds(a2.getId(), 15L);
        contentRepo.incrementWatchTimeSeconds(b1.getId(), 999L);

        assertThat(contentRepo.sumWatchTimeSecondsByCreatedBy(partnerA)).isEqualTo(25L);
    }

    @Test
    void sumWatchTimeSecondsByCreatedBy_returnsZeroNotNull_whenPartnerHasNoContent() {
        assertThat(contentRepo.sumWatchTimeSecondsByCreatedBy(UUID.randomUUID())).isEqualTo(0L);
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `cd api-service && ./gradlew test --tests "*.ContentWatchTimeRepositoryTest"`
Expected: FAIL — compile error, `Content.getWatchTimeSeconds()` / `incrementWatchTimeSeconds` / `sumWatchTimeSecondsByCreatedBy` don't exist

- [ ] **Step 3: Add the field to `Content.java`**

In `api-service/src/main/java/com/tinniestudio/api/shared/entity/Content.java`, right after the existing `viewCount` field:

```java
    @Column(nullable = false)
    private Long viewCount = 0L;

    @Column(nullable = false)
    private Long watchTimeSeconds = 0L;

```

- [ ] **Step 4: Add the queries to `ContentRepository.java`**

Right after `sumViewCountByCreatedBy`:

```java
    @Query("SELECT COALESCE(SUM(c.viewCount), 0) FROM Content c WHERE c.createdBy = :createdBy")
    Long sumViewCountByCreatedBy(@Param("createdBy") UUID createdBy);

    @Query("SELECT COALESCE(SUM(c.watchTimeSeconds), 0) FROM Content c WHERE c.createdBy = :createdBy")
    Long sumWatchTimeSecondsByCreatedBy(@Param("createdBy") UUID createdBy);

```

Right after `incrementViewCount`:

```java
    @Modifying
    @Transactional
    @Query("UPDATE Content c SET c.viewCount = c.viewCount + 1 WHERE c.id = :id")
    void incrementViewCount(@Param("id") UUID id);

    @Modifying
    @Transactional
    @Query("UPDATE Content c SET c.watchTimeSeconds = c.watchTimeSeconds + :delta WHERE c.id = :id")
    void incrementWatchTimeSeconds(@Param("id") UUID id, @Param("delta") long delta);

```

- [ ] **Step 5: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.ContentWatchTimeRepositoryTest"`
Expected: PASS (3 tests)

- [ ] **Step 6: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/shared/entity/Content.java \
        api-service/src/main/java/com/tinniestudio/api/modules/content/repository/ContentRepository.java \
        api-service/src/test/java/com/tinniestudio/api/modules/content/repository/ContentWatchTimeRepositoryTest.java
git commit -m "feat: add Content.watchTimeSeconds running total"
```

---

### Task 4: `ContentAnalyticsDailyRepository.upsertWatchTimeEvent`

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsDailyRepository.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsDailyRepositoryTest.java`

- [ ] **Step 1: Write the failing repository test**

```java
package com.tinniestudio.api.modules.analytics.repository;

import com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsDaily;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import com.tinniestudio.api.modules.contenttype.repository.ContentTypeRepository;
import com.tinniestudio.api.shared.entity.Content;
import com.tinniestudio.api.shared.entity.ContentType;
import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.MainCategory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@ActiveProfiles("test")
class ContentAnalyticsDailyRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("tinniestudio_analytics_daily_test")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @Autowired private ContentAnalyticsDailyRepository dailyRepo;
    @Autowired private ContentRepository contentRepo;
    @Autowired private ContentTypeRepository contentTypeRepo;

    private UUID newContentId() {
        ContentType movieType = contentTypeRepo.findBySlug("movie")
                .orElseThrow(() -> new IllegalStateException("V53 seed row 'movie' not found"));
        Content content = new Content();
        content.setTitle("Daily Repo Test " + System.nanoTime());
        content.setContentType(movieType);
        content.setStatus(ContentStatus.DRAFT);
        content.setMainCategory(MainCategory.MOVIES);
        content.setCreatedBy(UUID.randomUUID());
        return contentRepo.saveAndFlush(content).getId();
    }

    @Test
    void upsertWatchTimeEvent_insertsThenAccumulatesOnConflict() {
        UUID contentId = newContentId();
        LocalDate today = LocalDate.now();

        dailyRepo.upsertWatchTimeEvent(contentId, today, 20L);
        dailyRepo.upsertWatchTimeEvent(contentId, today, 5L);

        List<ContentAnalyticsDaily> rows = dailyRepo.findByContentIdAndAnalyticsDateBetweenOrderByAnalyticsDateAsc(
                contentId, today, today);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getWatchTimeSeconds()).isEqualTo(25L);
        // views/completions untouched by this upsert
        assertThat(rows.get(0).getViews()).isEqualTo(0);
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `cd api-service && ./gradlew test --tests "*.ContentAnalyticsDailyRepositoryTest"`
Expected: FAIL — compile error, `upsertWatchTimeEvent` does not exist

- [ ] **Step 3: Add the query**

In `ContentAnalyticsDailyRepository.java`, after `upsertCompletionEvent`:

```java
    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO content_analytics_daily
                (content_id, analytics_date, views, unique_viewers, completions, watch_time_seconds)
            VALUES (:contentId, :analyticsDate, 0, 0, 0, :deltaSeconds)
            ON CONFLICT (content_id, analytics_date) DO UPDATE
            SET watch_time_seconds = content_analytics_daily.watch_time_seconds + :deltaSeconds
            """)
    void upsertWatchTimeEvent(@Param("contentId") UUID contentId,
                              @Param("analyticsDate") LocalDate analyticsDate,
                              @Param("deltaSeconds") long deltaSeconds);
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.ContentAnalyticsDailyRepositoryTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsDailyRepository.java \
        api-service/src/test/java/com/tinniestudio/api/modules/analytics/repository/ContentAnalyticsDailyRepositoryTest.java
git commit -m "feat: add real watch-time upsert for content_analytics_daily"
```

---

### Task 5: `AnalyticsEventProcessor.processWatchTimeEvent`

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsEventProcessor.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/analytics/service/AnalyticsEventProcessorTest.java`

- [ ] **Step 1: Write the failing unit test**

```java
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
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `cd api-service && ./gradlew test --tests "*.AnalyticsEventProcessorTest"`
Expected: FAIL — compile error, `processWatchTimeEvent` / `ContentAnalyticsHourlyRepository` field don't exist on `AnalyticsEventProcessor`

- [ ] **Step 3: Implement**

Replace the full file:

```java
package com.tinniestudio.api.modules.analytics.service;

import com.tinniestudio.api.modules.analytics.repository.ContentAnalyticsDailyRepository;
import com.tinniestudio.api.modules.analytics.repository.ContentAnalyticsHourlyRepository;
import com.tinniestudio.api.modules.content.repository.ContentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * Dedicated Spring bean that owns the transactional write-side of analytics event
 * processing (called by {@link com.tinniestudio.api.modules.analytics.consumer.AnalyticsConsumer}
 * and, for watch-time, by {@code WatchTimeFlushJob}).
 *
 * <p>This logic used to live as {@code protected @Transactional} methods directly on the
 * {@code @RabbitListener} class, invoked via plain {@code this.method(...)} self-invocation.
 * Spring's proxy-based {@code @Transactional} can only intercept calls that arrive through the
 * Spring-managed proxy, so a same-class self-invocation bypasses the proxy entirely — the
 * {@code @Transactional} annotation was silently a no-op, and each repository call committed in
 * its own independent transaction. If the second write failed, the first write's effect was
 * never rolled back.
 *
 * <p>Extracting the logic into this separate bean means the caller now invokes a genuinely
 * different Spring-managed bean, so the call goes through the real transactional proxy and
 * {@code @Transactional} actually wraps every write below in one atomic unit.</p>
 */
@Service
@RequiredArgsConstructor
public class AnalyticsEventProcessor {

    private final ContentRepository contentRepo;
    private final ContentAnalyticsDailyRepository dailyRepo;
    private final ContentAnalyticsHourlyRepository hourlyRepo;

    /**
     * Atomically increments {@code contents.view_count} and upserts the corresponding
     * {@code content_analytics_daily} row for today. Both writes commit or roll back together.
     */
    @Transactional
    public void processViewEvent(UUID contentId) {
        contentRepo.incrementViewCount(contentId);
        dailyRepo.upsertViewEvent(contentId, LocalDate.now());
    }

    /**
     * Upserts a completion event into {@code content_analytics_daily} for today.
     */
    @Transactional
    public void processCompletionEvent(UUID contentId) {
        dailyRepo.upsertCompletionEvent(contentId, LocalDate.now());
    }

    /**
     * Applies an already-clamped watch-time delta (see PlaybackServiceImpl.recordProgress)
     * atomically to every place watch duration is surfaced: the content's lifetime running
     * total, today's daily rollup, and the current hour's rollup. Called either directly
     * (Redis-unavailable fallback) or from WatchTimeFlushJob once per drained buffer key.
     */
    @Transactional
    public void processWatchTimeEvent(UUID contentId, long deltaSeconds) {
        contentRepo.incrementWatchTimeSeconds(contentId, deltaSeconds);
        dailyRepo.upsertWatchTimeEvent(contentId, LocalDate.now(), deltaSeconds);
        hourlyRepo.upsertWatchTimeEvent(contentId, Instant.now().truncatedTo(ChronoUnit.HOURS), deltaSeconds);
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.AnalyticsEventProcessorTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsEventProcessor.java \
        api-service/src/test/java/com/tinniestudio/api/modules/analytics/service/AnalyticsEventProcessorTest.java
git commit -m "feat: add AnalyticsEventProcessor.processWatchTimeEvent"
```

---

### Task 6: `WatchTimeBufferService` (Redis hot path, fail-open)

**Files:**
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/WatchTimeBufferService.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/analytics/service/WatchTimeBufferServiceTest.java`

- [ ] **Step 1: Write the failing unit test**

```java
package com.tinniestudio.api.modules.analytics.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.UUID;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WatchTimeBufferServiceTest {

    @Mock RedisTemplate<String, Object> redisTemplate;
    @Mock ValueOperations<String, Object> valueOperations;
    @Mock AnalyticsEventProcessor eventProcessor;

    @InjectMocks WatchTimeBufferService bufferService;

    @Test
    void increment_incrbysTheBufferKey_onHealthyRedis() {
        UUID contentId = UUID.randomUUID();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        bufferService.increment(contentId, 12L);

        verify(valueOperations).increment("watchbuffer:" + contentId, 12L);
        verifyNoInteractions(eventProcessor);
    }

    @Test
    void increment_fallsBackToDirectWrite_whenRedisUnavailable() {
        UUID contentId = UUID.randomUUID();
        when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));

        bufferService.increment(contentId, 12L);

        verify(eventProcessor).processWatchTimeEvent(contentId, 12L);
    }

    @Test
    void increment_ignoresNonPositiveDelta() {
        bufferService.increment(UUID.randomUUID(), 0L);

        verifyNoInteractions(redisTemplate, eventProcessor);
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `cd api-service && ./gradlew test --tests "*.WatchTimeBufferServiceTest"`
Expected: FAIL — compile error, `WatchTimeBufferService` does not exist

- [ ] **Step 3: Implement**

```java
package com.tinniestudio.api.modules.analytics.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Hot-path write target for watch-duration heartbeats (one call per PROGRESS_TRACKED event with
 * a positive delta). Buffers deltas in Redis via INCRBY instead of writing Postgres directly —
 * WatchTimeFlushJob periodically drains these counters into the real tables.
 *
 * <p>INCRBY (ValueOperations#increment(K, long)) operates on the raw Redis wire value via
 * RedisConnection#stringCommands directly — it never goes through the template's configured
 * value serializer — so it's safe to share the app-wide RedisTemplate&lt;String, Object&gt; bean
 * here even though its value serializer is GenericJackson2JsonRedisSerializer. See
 * WatchTimeFlushJob for why *reading* this key back needs a different approach.
 *
 * <p>Unlike RedisRateLimiterService's fail-open/fail-closed split, there is no safe "fail closed"
 * option for losing watch-time data, so any Redis failure here — not just a connectivity error —
 * falls back to writing the event straight to Postgres via AnalyticsEventProcessor (the original,
 * non-buffered path): slower during an outage, never silently dropped.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WatchTimeBufferService {

    public static final String BUFFER_KEY_PREFIX = "watchbuffer:";

    private final RedisTemplate<String, Object> redisTemplate;
    private final AnalyticsEventProcessor eventProcessor;

    public void increment(UUID contentId, long deltaSeconds) {
        if (deltaSeconds <= 0) return;
        try {
            redisTemplate.opsForValue().increment(BUFFER_KEY_PREFIX + contentId, deltaSeconds);
        } catch (Exception e) {
            log.warn("Redis unavailable buffering watch time for content {} — writing directly: {}",
                    contentId, e.getMessage());
            eventProcessor.processWatchTimeEvent(contentId, deltaSeconds);
        }
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.WatchTimeBufferServiceTest"`
Expected: PASS (3 tests)

- [ ] **Step 5: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/WatchTimeBufferService.java \
        api-service/src/test/java/com/tinniestudio/api/modules/analytics/service/WatchTimeBufferServiceTest.java
git commit -m "feat: add Redis-buffered watch-time increment with fail-open"
```

---

### Task 7: `WatchTimeFlushJob` (60s scheduled drain)

**Files:**
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/jobs/WatchTimeFlushJob.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/jobs/WatchTimeFlushJobTest.java`

- [ ] **Step 1: Write the failing unit test**

```java
package com.tinniestudio.api.modules.jobs;

import com.tinniestudio.api.modules.analytics.service.AnalyticsEventProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WatchTimeFlushJobTest {

    @Mock RedisTemplate<String, Object> redisTemplate;
    @Mock RedisConnectionFactory connectionFactory;
    @Mock RedisConnection connection;
    @Mock Cursor<byte[]> cursor;
    @Mock AnalyticsEventProcessor eventProcessor;

    @Test
    void flush_appliesNonZeroDeltaAndSkipsZero() {
        UUID contentA = UUID.randomUUID();
        UUID contentB = UUID.randomUUID();
        String keyA = "watchbuffer:" + contentA;
        String keyB = "watchbuffer:" + contentB;

        when(redisTemplate.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, true, false);
        when(cursor.next()).thenReturn(
                keyA.getBytes(StandardCharsets.UTF_8),
                keyB.getBytes(StandardCharsets.UTF_8));
        when(redisTemplate.execute(any(RedisScript.class), any(RedisSerializer.class), any(RedisSerializer.class),
                eq(List.of(keyA)))).thenReturn(15L);
        when(redisTemplate.execute(any(RedisScript.class), any(RedisSerializer.class), any(RedisSerializer.class),
                eq(List.of(keyB)))).thenReturn(0L);

        WatchTimeFlushJob job = new WatchTimeFlushJob(redisTemplate, eventProcessor);
        job.flush();

        verify(eventProcessor).processWatchTimeEvent(contentA, 15L);
        verify(eventProcessor, never()).processWatchTimeEvent(eq(contentB), anyLong());
    }

    @Test
    void flush_swallowsExceptionsSoNextCycleCanRetry() {
        when(redisTemplate.getConnectionFactory()).thenThrow(new RuntimeException("redis down"));

        WatchTimeFlushJob job = new WatchTimeFlushJob(redisTemplate, eventProcessor);

        job.flush(); // must not throw
        verifyNoInteractions(eventProcessor);
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `cd api-service && ./gradlew test --tests "*.WatchTimeFlushJobTest"`
Expected: FAIL — compile error, `WatchTimeFlushJob` does not exist

- [ ] **Step 3: Implement**

```java
package com.tinniestudio.api.modules.jobs;

import com.tinniestudio.api.modules.analytics.service.AnalyticsEventProcessor;
import com.tinniestudio.api.modules.analytics.service.WatchTimeBufferService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.GenericToStringSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.UUID;

/**
 * Drains the Redis watch-time buffer (see WatchTimeBufferService) into Postgres every 60s.
 *
 * <p>No JobLogger/job_execution_log entry here, unlike WeeklyAnalyticsRollupJob — that table is
 * for infrequent, audited jobs; logging every 60s run would add ~1440 rows/day for a routine
 * drain loop. Plain SLF4J logging is enough.
 *
 * <p>No @SchedulerLock either: the GET+DEL Lua script below is atomic per-key even with multiple
 * app instances flushing concurrently, so two instances just safely split the work rather than
 * double-counting (both running SCAN every cycle is mildly redundant, not incorrect).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WatchTimeFlushJob {

    private final RedisTemplate<String, Object> redisTemplate;
    private final AnalyticsEventProcessor eventProcessor;

    // Atomically read-and-clear a counter in one round trip: no window where a concurrent
    // INCRBY (a heartbeat landing mid-flush) could be read then immediately wiped by a plain DEL.
    private static final RedisScript<Long> GET_AND_DELETE_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1]) " +
            "if v then redis.call('DEL', KEYS[1]) end " +
            "return v",
            Long.class);

    // Same gotcha RedisRateLimiterService already documents: the shared template's default
    // value serializer is JSON, but INCRBY writes (and this script reads) a plain Redis integer
    // string — script args/result need plain wire-type serializers, never the template's JSON
    // default, or deserialization fails.
    private static final RedisSerializer<String> SCRIPT_ARGS_SERIALIZER = new StringRedisSerializer();
    private static final RedisSerializer<Long> SCRIPT_RESULT_SERIALIZER = new GenericToStringSerializer<>(Long.class);

    @Scheduled(fixedRate = 60_000)
    public void flush() {
        int flushed = 0;
        try (RedisConnection connection = redisTemplate.getConnectionFactory().getConnection()) {
            Cursor<byte[]> cursor = connection.scan(ScanOptions.scanOptions()
                    .match(WatchTimeBufferService.BUFFER_KEY_PREFIX + "*")
                    .count(200)
                    .build());
            while (cursor.hasNext()) {
                String key = new String(cursor.next(), StandardCharsets.UTF_8);
                Long delta = redisTemplate.execute(GET_AND_DELETE_SCRIPT,
                        SCRIPT_ARGS_SERIALIZER, SCRIPT_RESULT_SERIALIZER,
                        Collections.singletonList(key));
                if (delta == null || delta <= 0) continue;

                UUID contentId = UUID.fromString(key.substring(WatchTimeBufferService.BUFFER_KEY_PREFIX.length()));
                eventProcessor.processWatchTimeEvent(contentId, delta);
                flushed++;
            }
        } catch (Exception e) {
            log.error("WatchTimeFlushJob failed mid-flush — remaining keys retried next cycle: {}", e.getMessage(), e);
        }
        if (flushed > 0) {
            log.debug("WatchTimeFlushJob flushed {} content watch-time buffer(s)", flushed);
        }
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.WatchTimeFlushJobTest"`
Expected: PASS (2 tests)

- [ ] **Step 5: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/jobs/WatchTimeFlushJob.java \
        api-service/src/test/java/com/tinniestudio/api/modules/jobs/WatchTimeFlushJobTest.java
git commit -m "feat: add WatchTimeFlushJob draining the Redis buffer every 60s"
```

---

### Task 8: `PlaybackServiceImpl` — compute and publish the clamped delta

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/playback/service/PlaybackServiceImpl.java:240-313`
- Test: `api-service/src/test/java/com/tinniestudio/api/modules/playback/service/PlaybackServiceImplTest.java`

- [ ] **Step 1: Write the failing unit test**

```java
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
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
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `cd api-service && ./gradlew test --tests "*.PlaybackServiceImplTest"`
Expected: FAIL — `watchedDeltaSeconds` key missing from the published message (NPE unboxing `null` to `long` in `capturedDelta()`, or the message map has no such key)

- [ ] **Step 3: Implement — capture old progress and compute the clamp**

In `PlaybackServiceImpl.recordProgress`, right after the `progress` variable is resolved (existing row or new) and before `progress.setProgressSeconds(...)` is called:

```java
        WatchProgress progress;
        if (req.getEpisodeId() != null) {
            progress = watchProgressRepo.findByUserIdAndEpisodeId(userId, req.getEpisodeId())
                .orElseGet(() -> {
                    Episode ep = episodeRepo.findById(req.getEpisodeId())
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Episode not found"));
                    WatchProgress w = new WatchProgress();
                    w.setUserId(userId);
                    w.setEpisodeId(req.getEpisodeId());
                    w.setContentId(ep.getSeason().getContent().getId());  // safe: @Transactional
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

        // Watch-duration delta since the last heartbeat for this content/episode. The client
        // (usePlaybackProgress.ts) reports absolute position every 15s, not elapsed watch time,
        // so this is derived server-side: floor negative deltas (backward seeks never subtract),
        // cap at 30s = 2x the 15s heartbeat interval (forward seeks don't get credited as watched
        // time, while normal network/backgrounding jitter is tolerated). See the design spec for
        // the accepted "15-30s of real watching is indistinguishable from a 15-30s forward seek"
        // tradeoff.
        int oldProgressSeconds = progress.getProgressSeconds() != null ? progress.getProgressSeconds() : 0;
        long rawDelta = (long) req.getProgressSeconds() - oldProgressSeconds;
        long watchedDeltaSeconds = Math.max(0, Math.min(rawDelta, 30));

        progress.setProgressSeconds(req.getProgressSeconds());
```

- [ ] **Step 4: Implement — publish the delta on the message**

Replace the existing analytics-publish block near the end of the method:

```java
        // Best-effort analytics publish
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.QUEUE_ANALYTICS_INGEST, Map.of(
                "type", "PROGRESS_TRACKED",
                "userId", userId.toString(),
                "contentId", progress.getContentId() != null ? progress.getContentId().toString() : "",
                "episodeId", req.getEpisodeId() != null ? req.getEpisodeId().toString() : "",
                "progressSeconds", req.getProgressSeconds(),
                "durationSeconds", req.getDurationSeconds(),
                "watchedDeltaSeconds", watchedDeltaSeconds
            ));
        } catch (Exception e) {
            log.warn("Analytics publish failed (non-critical): {}", e.getMessage());
        }
```

- [ ] **Step 5: Run the test to verify it passes**

Run: `cd api-service && ./gradlew test --tests "*.PlaybackServiceImplTest"`
Expected: PASS (4 tests)

- [ ] **Step 6: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/playback/service/PlaybackServiceImpl.java \
        api-service/src/test/java/com/tinniestudio/api/modules/playback/service/PlaybackServiceImplTest.java
git commit -m "feat: compute clamped watch-time delta in PlaybackServiceImpl.recordProgress"
```

---

### Task 9: `AnalyticsConsumer` — forward the delta to the buffer

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/consumer/AnalyticsConsumer.java`
- Modify: `api-service/src/test/java/com/tinniestudio/api/modules/analytics/consumer/AnalyticsConsumerTest.java`

- [ ] **Step 1: Add the failing test cases**

Add `@Mock WatchTimeBufferService watchTimeBufferService;` next to the existing `@Mock AnalyticsEventProcessor eventProcessor;` field, then add these two tests to the existing file:

```java
    @Test
    void handleProgressTracked_buffersWatchTime_whenDeltaPresentAndPositive() {
        UUID contentId = UUID.randomUUID();

        consumer.handleAnalyticsEvent(Map.of(
            "type", "PROGRESS_TRACKED",
            "contentId", contentId.toString(),
            "userId", UUID.randomUUID().toString(),
            "progressSeconds", 50,
            "durationSeconds", 100,
            "watchedDeltaSeconds", 15L
        ));

        verify(watchTimeBufferService).increment(contentId, 15L);
    }

    @Test
    void handleProgressTracked_skipsBuffering_whenDeltaIsZero() {
        UUID contentId = UUID.randomUUID();

        consumer.handleAnalyticsEvent(Map.of(
            "type", "PROGRESS_TRACKED",
            "contentId", contentId.toString(),
            "userId", UUID.randomUUID().toString(),
            "progressSeconds", 50,
            "durationSeconds", 100,
            "watchedDeltaSeconds", 0L
        ));

        verifyNoInteractions(watchTimeBufferService);
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `cd api-service && ./gradlew test --tests "*.AnalyticsConsumerTest"`
Expected: FAIL — compile error, `AnalyticsConsumer` has no `watchTimeBufferService` field to inject into, or `increment` never called

- [ ] **Step 3: Implement**

In `AnalyticsConsumer.java`, add the field and update `handleProgressTracked`:

```java
    private final AnalyticsEventProcessor eventProcessor;
    private final WatchTimeBufferService watchTimeBufferService;
```

```java
    private void handleProgressTracked(Map<String, Object> message) {
        String contentIdStr = (String) message.get("contentId");
        if (contentIdStr == null || contentIdStr.isBlank()) {
            log.warn("PROGRESS_TRACKED missing contentId — skipping");
            return;
        }

        Object progressObj  = message.get("progressSeconds");
        Object durationObj  = message.get("durationSeconds");
        if (progressObj == null || durationObj == null) {
            log.warn("PROGRESS_TRACKED missing progress/duration values — skipping");
            return;
        }

        double progress = toDouble(progressObj);
        double duration = toDouble(durationObj);
        if (duration <= 0) return;

        UUID contentId = UUID.fromString(contentIdStr);

        if (progress / duration >= 0.90) {
            eventProcessor.processCompletionEvent(contentId);
            log.debug("PROGRESS_TRACKED completion upserted for content {}", contentId);
        }

        Object deltaObj = message.get("watchedDeltaSeconds");
        if (deltaObj != null) {
            long delta = (long) toDouble(deltaObj);
            if (delta > 0) {
                watchTimeBufferService.increment(contentId, delta);
            }
        }
    }
```

Add the import: `import com.tinniestudio.api.modules.analytics.service.WatchTimeBufferService;`

- [ ] **Step 4: Run the tests to verify they pass**

Run: `cd api-service && ./gradlew test --tests "*.AnalyticsConsumerTest"`
Expected: PASS (all tests, including the two new ones)

- [ ] **Step 5: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/consumer/AnalyticsConsumer.java \
        api-service/src/test/java/com/tinniestudio/api/modules/analytics/consumer/AnalyticsConsumerTest.java
git commit -m "feat: forward watch-time delta from PROGRESS_TRACKED to WatchTimeBufferService"
```

---

### Task 10: Hourly summary DTOs + `AnalyticsService`/`AnalyticsServiceImpl`, and real `totalWatchTimeSeconds`

**Files:**
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/ContentAnalyticsHourlyDto.java`
- Create: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/HourlyAnalyticsSummaryResponse.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/AnalyticsSummaryResponse.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/WeeklyAnalyticsSummaryResponse.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsService.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsServiceImpl.java`
- Modify: `api-service/src/test/java/com/tinniestudio/api/modules/analytics/service/AnalyticsServiceImplTest.java`

- [ ] **Step 1: Write the failing unit tests**

Add `@Mock ContentAnalyticsHourlyRepository hourlyRepo;` to the existing mocks in `AnalyticsServiceImplTest`, then add:

```java
    @Test
    @DisplayName("getContentAnalytics includes a real totalWatchTimeSeconds sum, not just the average")
    void getContentAnalytics_totalWatchTimeSeconds_sumsAcrossDays() {
        UUID contentId = UUID.randomUUID();
        Content content = new Content();
        content.setCreatedBy(partnerId);
        when(contentRepo.findById(contentId)).thenReturn(java.util.Optional.of(content));

        com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsDaily day1 =
                new com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsDaily();
        day1.setContentId(contentId);
        day1.setAnalyticsDate(LocalDate.of(2026, 11, 1));
        day1.setWatchTimeSeconds(100L);
        com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsDaily day2 =
                new com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsDaily();
        day2.setContentId(contentId);
        day2.setAnalyticsDate(LocalDate.of(2026, 11, 2));
        day2.setWatchTimeSeconds(50L);

        when(dailyRepo.findByContentIdAndAnalyticsDateBetweenOrderByAnalyticsDateAsc(any(), any(), any()))
                .thenReturn(List.of(day1, day2));

        AnalyticsSummaryResponse result = service.getContentAnalytics(
                contentId, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2), partnerId, false);

        assertThat(result.totalWatchTimeSeconds()).isEqualTo(150L);
        assertThat(result.avgWatchTimeSeconds()).isEqualByComparingTo("75.00");
    }

    @Test
    @DisplayName("getContentAnalyticsHourly returns rows scoped to the given window, 404 if not owned")
    void getContentAnalyticsHourly_returnsHourlyRows() {
        UUID contentId = UUID.randomUUID();
        Content content = new Content();
        content.setCreatedBy(partnerId);
        when(contentRepo.findById(contentId)).thenReturn(java.util.Optional.of(content));

        java.time.Instant from = java.time.Instant.parse("2026-11-27T00:00:00Z");
        java.time.Instant to = java.time.Instant.parse("2026-11-28T00:00:00Z");
        com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourly hour =
                new com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourly();
        hour.setContentId(contentId);
        hour.setHourStart(from);
        hour.setWatchTimeSeconds(42L);
        when(hourlyRepo.findByContentIdAndHourStartBetweenOrderByHourStartAsc(contentId, from, to))
                .thenReturn(List.of(hour));

        var result = service.getContentAnalyticsHourly(contentId, from, to, partnerId, false);

        assertThat(result.totalWatchTimeSeconds()).isEqualTo(42L);
        assertThat(result.hourly()).hasSize(1);
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `cd api-service && ./gradlew test --tests "*.AnalyticsServiceImplTest"`
Expected: FAIL — compile errors (`totalWatchTimeSeconds()` doesn't exist on `AnalyticsSummaryResponse`, `getContentAnalyticsHourly` doesn't exist, `hourlyRepo` field doesn't exist on the impl)

- [ ] **Step 3: Add the hourly DTOs**

```java
// ContentAnalyticsHourlyDto.java
package com.tinniestudio.api.modules.analytics.dto;

import com.tinniestudio.api.modules.analytics.entity.ContentAnalyticsHourly;

import java.time.Instant;
import java.util.UUID;

public record ContentAnalyticsHourlyDto(UUID contentId, Instant hourStart, Long watchTimeSeconds) {
    public static ContentAnalyticsHourlyDto from(ContentAnalyticsHourly e) {
        return new ContentAnalyticsHourlyDto(e.getContentId(), e.getHourStart(), e.getWatchTimeSeconds());
    }
}
```

```java
// HourlyAnalyticsSummaryResponse.java
package com.tinniestudio.api.modules.analytics.dto;

import java.util.List;

public record HourlyAnalyticsSummaryResponse(long totalWatchTimeSeconds, List<ContentAnalyticsHourlyDto> hourly) {}
```

- [ ] **Step 4: Add `totalWatchTimeSeconds` to the existing summary DTOs**

```java
// AnalyticsSummaryResponse.java
public record AnalyticsSummaryResponse(
        long totalViews,
        long totalCompletions,
        long totalUniqueViewers,
        long totalWatchTimeSeconds,
        BigDecimal avgWatchTimeSeconds,
        List<ContentAnalyticsDailyDto> daily
) {}
```

```java
// WeeklyAnalyticsSummaryResponse.java
public record WeeklyAnalyticsSummaryResponse(
        long totalViews,
        long totalCompletions,
        long totalUniqueViewers,
        long totalWatchTimeSeconds,
        BigDecimal avgWatchTimeSeconds,
        List<ContentAnalyticsWeeklyDto> weekly
) {}
```

- [ ] **Step 5: Add the method declarations to `AnalyticsService`**

```java
    /** Hourly watch-duration buckets for a content item. No server-side default window — the
     *  caller always supplies from/to (see partner-web's bar-chart windowing rule). */
    HourlyAnalyticsSummaryResponse getContentAnalyticsHourly(UUID contentId, Instant from, Instant to,
                                                              UUID requesterId, boolean isAdmin);

    HourlyAnalyticsSummaryResponse getPartnerAnalyticsHourly(UUID partnerId, Instant from, Instant to);
```

Add imports: `import com.tinniestudio.api.modules.analytics.dto.HourlyAnalyticsSummaryResponse;` and `import java.time.Instant;`

- [ ] **Step 6: Implement in `AnalyticsServiceImpl`**

Add the field and constructor dependency (via `@RequiredArgsConstructor`, just add the field):

```java
    private final ContentAnalyticsHourlyRepository hourlyRepo;
```

Replace `toSummary` and `toWeeklySummary` to hoist the watch-time sum out of the if/else and thread it into the constructor call:

```java
    private AnalyticsSummaryResponse toSummary(List<ContentAnalyticsDaily> rows) {
        long totalViews = rows.stream()
                .mapToLong(r -> r.getViews() != null ? r.getViews() : 0L)
                .sum();
        long totalCompletions = rows.stream()
                .mapToLong(r -> r.getCompletions() != null ? r.getCompletions() : 0L)
                .sum();
        long totalUniqueViewers = rows.stream()
                .mapToLong(r -> r.getUniqueViewers() != null ? r.getUniqueViewers() : 0L)
                .sum();
        long totalWatch = rows.stream()
                .mapToLong(r -> r.getWatchTimeSeconds() != null ? r.getWatchTimeSeconds() : 0L)
                .sum();

        BigDecimal avgWatch = rows.isEmpty()
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(totalWatch).divide(BigDecimal.valueOf(rows.size()), 2, RoundingMode.HALF_UP);

        List<ContentAnalyticsDailyDto> daily = rows.stream()
                .map(ContentAnalyticsDailyDto::from)
                .toList();

        return new AnalyticsSummaryResponse(totalViews, totalCompletions, totalUniqueViewers, totalWatch, avgWatch, daily);
    }

    private WeeklyAnalyticsSummaryResponse toWeeklySummary(List<ContentAnalyticsWeekly> rows) {
        long totalViews = rows.stream()
                .mapToLong(r -> r.getViews() != null ? r.getViews() : 0L)
                .sum();
        long totalCompletions = rows.stream()
                .mapToLong(r -> r.getCompletions() != null ? r.getCompletions() : 0L)
                .sum();
        long totalUniqueViewers = rows.stream()
                .mapToLong(r -> r.getUniqueViewers() != null ? r.getUniqueViewers() : 0L)
                .sum();
        long totalWatch = rows.stream()
                .mapToLong(r -> r.getWatchTimeSeconds() != null ? r.getWatchTimeSeconds() : 0L)
                .sum();

        BigDecimal avgWatch = rows.isEmpty()
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(totalWatch).divide(BigDecimal.valueOf(rows.size()), 2, RoundingMode.HALF_UP);

        List<ContentAnalyticsWeeklyDto> weekly = rows.stream()
                .map(ContentAnalyticsWeeklyDto::from)
                .toList();

        return new WeeklyAnalyticsSummaryResponse(totalViews, totalCompletions, totalUniqueViewers, totalWatch, avgWatch, weekly);
    }
```

Add the two new interface methods plus a private helper, right after `getPartnerAnalyticsWeekly`:

```java
    // -----------------------------------------------------------------------
    // Hourly watch-duration buckets (Watch Duration Tracking design, 2026-11-27)
    // -----------------------------------------------------------------------

    @Override
    @Transactional(readOnly = true)
    public HourlyAnalyticsSummaryResponse getContentAnalyticsHourly(UUID contentId, Instant from, Instant to,
                                                                     UUID requesterId, boolean isAdmin) {
        Content content = contentRepo.findById(contentId)
                .orElseThrow(() -> new ResourceNotFoundException("Content not found: " + contentId));
        if (!isAdmin && !content.getCreatedBy().equals(requesterId)) {
            throw new ResourceNotFoundException("Content not found: " + contentId);
        }
        List<ContentAnalyticsHourly> rows =
                hourlyRepo.findByContentIdAndHourStartBetweenOrderByHourStartAsc(contentId, from, to);
        return toHourlySummary(rows);
    }

    @Override
    @Transactional(readOnly = true)
    public HourlyAnalyticsSummaryResponse getPartnerAnalyticsHourly(UUID partnerId, Instant from, Instant to) {
        List<UUID> contentIds = contentRepo.findByCreatedBy(partnerId).stream().map(Content::getId).toList();
        if (contentIds.isEmpty()) {
            return toHourlySummary(List.of());
        }
        List<ContentAnalyticsHourly> rows =
                hourlyRepo.findByContentIdInAndHourStartBetweenOrderByHourStartAsc(contentIds, from, to);
        return toHourlySummary(rows);
    }

    private HourlyAnalyticsSummaryResponse toHourlySummary(List<ContentAnalyticsHourly> rows) {
        long totalWatch = rows.stream()
                .mapToLong(r -> r.getWatchTimeSeconds() != null ? r.getWatchTimeSeconds() : 0L)
                .sum();
        List<ContentAnalyticsHourlyDto> hourly = rows.stream().map(ContentAnalyticsHourlyDto::from).toList();
        return new HourlyAnalyticsSummaryResponse(totalWatch, hourly);
    }
```

Add imports: `ContentAnalyticsHourly`, `ContentAnalyticsHourlyRepository`, `ContentAnalyticsHourlyDto`, `HourlyAnalyticsSummaryResponse`, `java.time.Instant`.

Also update `toCsv` — no change needed there (CSV export stays daily-only, out of scope).

- [ ] **Step 7: Run the tests to verify they pass**

Run: `cd api-service && ./gradlew test --tests "*.AnalyticsServiceImplTest"`
Expected: PASS (all tests, including the two new ones)

- [ ] **Step 8: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/dto/ \
        api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsService.java \
        api-service/src/main/java/com/tinniestudio/api/modules/analytics/service/AnalyticsServiceImpl.java \
        api-service/src/test/java/com/tinniestudio/api/modules/analytics/service/AnalyticsServiceImplTest.java
git commit -m "feat: add hourly analytics summaries and real totalWatchTimeSeconds"
```

---

### Task 11: `AnalyticsController` — hourly endpoints

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/analytics/controller/AnalyticsController.java`

No new test file: this controller has no existing test class (the existing endpoints are covered indirectly, if at all, by higher-level tests), and a thin controller method delegating straight to an already-tested service method (Task 10) doesn't carry enough independent logic to justify a new one here. Verified manually via `curl` once the backend is running (see Task 12's note) or in the frontend plan's manual run-through.

- [ ] **Step 1: Add the two endpoints**

After `getPartnerAnalyticsWeekly`, before `getAdminRevenueAnalytics`:

```java
    @Operation(summary = "Get hourly watch-duration buckets for a content item (caller supplies from/to)")
    @GetMapping("/contents/{id}/hourly")
    @PreAuthorize("hasRole('ADMIN') or hasRole('PARTNER')")
    public ResponseEntity<HourlyAnalyticsSummaryResponse> getContentAnalyticsHourly(
            @PathVariable UUID id,
            @RequestParam Instant from,
            @RequestParam Instant to,
            @AuthenticationPrincipal UserDetails principal) {

        UUID userId = CurrentUser.id(principal);
        boolean isAdmin = principal.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));

        return ResponseEntity.ok(analyticsService.getContentAnalyticsHourly(id, from, to, userId, isAdmin));
    }

    @Operation(summary = "Get partner's own hourly watch-duration buckets across all content (caller supplies from/to)")
    @GetMapping("/partners/me/hourly")
    @PreAuthorize("hasRole('PARTNER') or hasRole('ADMIN')")
    public ResponseEntity<HourlyAnalyticsSummaryResponse> getPartnerAnalyticsHourly(
            @RequestParam Instant from,
            @RequestParam Instant to,
            @AuthenticationPrincipal UserDetails principal) {

        UUID userId = CurrentUser.id(principal);
        return ResponseEntity.ok(analyticsService.getPartnerAnalyticsHourly(userId, from, to));
    }
```

Add imports: `import com.tinniestudio.api.modules.analytics.dto.HourlyAnalyticsSummaryResponse;` and `import java.time.Instant;`. `from`/`to` deliberately have no `@DateTimeFormat` annotation and no `defaultValue` — Spring Boot's default conversion service already parses ISO-8601 instant strings (e.g. `2026-11-27T10:00:00Z`) into `java.time.Instant`, and per the design spec there is intentionally no server-side default window for these two endpoints (the frontend always computes and supplies `from`/`to`).

- [ ] **Step 2: Build and sanity-check**

Run: `cd api-service && ./gradlew compileJava`
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 3: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/analytics/controller/AnalyticsController.java
git commit -m "feat: add hourly watch-duration endpoints to AnalyticsController"
```

---

### Task 12: Partner-facing fields — dashboard total, per-content duration, top-content endpoint

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/partner/dto/PartnerDashboardResponse.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/partner/service/PartnerServiceImpl.java:66-75`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/partner/dto/PartnerContentResponse.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/content/dto/ContentResponse.java`
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/partner/controller/PartnerController.java`
- Test: add to `api-service/src/test/java/com/tinniestudio/api/modules/partner/service/PartnerServiceImplTest.java` if it exists, otherwise skip (see Step 1 note)

- [ ] **Step 1: Check for an existing `PartnerServiceImplTest`**

Run: `find api-service/src/test -iname "PartnerServiceImplTest.java"`

If it exists, add a test asserting `getDashboard` returns a non-null `totalWatchDurationSeconds` sourced from `sumWatchTimeSecondsByCreatedBy` (mirror whatever pattern that file already uses for `totalViewCount`). If it doesn't exist, this task's change is thin wiring over Task 3's already-tested repository query — proceed to Step 2 without adding a new test file, to avoid scaffolding an entire new Mockito test class for one field.

- [ ] **Step 2: `PartnerDashboardResponse` — add the field**

```java
package com.tinniestudio.api.modules.partner.dto;

// Deliberately no audit_log-derived field here (e.g. recentActivity) — CLAUDE.md Batch 13 #9
// (clarified 2026-08-01): audit_log data must never appear in any partner-facing response/DTO,
// not even a partner's own actorId slice of it. Admin keeps its own AuditLogResponse/dashboard
// for that (see AdminDashboardServiceImpl).
public record PartnerDashboardResponse(
    long publishedContentCount,
    long contentInReview,
    long activeUploads,
    long totalViewCount,
    long totalWatchDurationSeconds
) {}
```

- [ ] **Step 3: `PartnerServiceImpl.getDashboard` — populate it**

```java
    @Override
    @Transactional(readOnly = true)
    public PartnerDashboardResponse getDashboard(UUID userId) {
        requireProfile(userId);
        long published  = contentRepo.countByCreatedByAndStatus(userId, ContentStatus.PUBLISHED);
        long inReview   = contentRepo.countByCreatedByAndStatus(userId, ContentStatus.REVIEW);
        long processing = videoAssetRepo.countByContent_CreatedByAndProcessingStatus(userId, ProcessingStatus.PROCESSING);
        Long viewsLong  = contentRepo.sumViewCountByCreatedBy(userId);
        long totalViews = viewsLong != null ? viewsLong : 0L;
        Long watchLong  = contentRepo.sumWatchTimeSecondsByCreatedBy(userId);
        long totalWatch = watchLong != null ? watchLong : 0L;

        return new PartnerDashboardResponse(published, inReview, processing, totalViews, totalWatch);
    }
```

- [ ] **Step 4: `PartnerContentResponse` and `ContentResponse` — add `watchTimeSeconds`**

In `PartnerContentResponse.java`:

```java
public record PartnerContentResponse(
    UUID id, String title, String slug, String description, String shortDescription,
    com.tinniestudio.api.modules.contenttype.dto.ContentTypeResponse contentType,
    String mainCategory,
    String status, String maturityRating,
    LocalDate releaseDate, String language, String country,
    Boolean featured, Boolean comingSoon, Long viewCount, Long watchTimeSeconds,
    Integer durationSeconds, String posterUrl, String thumbnailUrl,
    BigDecimal averageRating, Integer reviewCount,
    List<String> categoryNames, Instant publishedAt, String rejectionReason
) {
    public static PartnerContentResponse from(Content c) {
        return new PartnerContentResponse(
            c.getId(), c.getTitle(), c.getSlug(),
            c.getDescription(), c.getShortDescription(),
            com.tinniestudio.api.modules.contenttype.dto.ContentTypeResponse.from(c.getContentType()),
            c.getMainCategory().getSlug(),
            c.getStatus().name(), c.getMaturityRating().name(),
            c.getReleaseDate(), c.getLanguage(), c.getCountry(),
            c.getFeatured(), c.getComingSoon(), c.getViewCount(), c.getWatchTimeSeconds(),
            c.getDurationSeconds(), c.getPosterUrl(), c.getThumbnailUrl(),
            c.getAverageRating(), c.getReviewCount(),
            c.getCategories().stream().map(cat -> cat.getName()).toList(),
            c.getPublishedAt(), c.getRejectionReason()
        );
    }

    /** For create/update, which go through ContentService and get back a ContentResponse. */
    public static PartnerContentResponse from(ContentResponse c) {
        return new PartnerContentResponse(
            c.id(), c.title(), c.slug(), c.description(), c.shortDescription(),
            c.contentType(), c.mainCategory(), c.status(), c.maturityRating(),
            c.releaseDate(), c.language(), c.country(),
            c.featured(), c.comingSoon(), c.viewCount(), c.watchTimeSeconds(),
            c.durationSeconds(), c.posterUrl(), c.thumbnailUrl(),
            c.averageRating(), c.reviewCount(),
            c.categoryNames(), c.publishedAt(), c.rejectionReason()
        );
    }
}
```

In `ContentResponse.java`:

```java
public record ContentResponse(
    UUID id, String title, String slug, String description, String shortDescription,
    com.tinniestudio.api.modules.contenttype.dto.ContentTypeResponse contentType,
    String mainCategory,
    String status, String maturityRating,
    LocalDate releaseDate, String language, String country,
    Boolean featured, Boolean comingSoon, Long viewCount, Long watchTimeSeconds,
    Integer durationSeconds, String posterUrl, String thumbnailUrl,
    BigDecimal averageRating, Integer reviewCount,
    List<String> categoryNames, Instant publishedAt, String rejectionReason
) {
    public static ContentResponse from(Content c) {
        return new ContentResponse(
            c.getId(), c.getTitle(), c.getSlug(),
            c.getDescription(), c.getShortDescription(),
            com.tinniestudio.api.modules.contenttype.dto.ContentTypeResponse.from(c.getContentType()),
            c.getMainCategory().getSlug(),
            c.getStatus().name(), c.getMaturityRating().name(),
            c.getReleaseDate(), c.getLanguage(), c.getCountry(),
            c.getFeatured(), c.getComingSoon(), c.getViewCount(), c.getWatchTimeSeconds(),
            c.getDurationSeconds(), c.getPosterUrl(), c.getThumbnailUrl(),
            c.getAverageRating(), c.getReviewCount(),
            c.getCategories().stream().map(cat -> cat.getName()).toList(),
            c.getPublishedAt(), c.getRejectionReason()
        );
    }
}
```

**Check for other callers of these two constructors** before moving on — adding a field to the middle of a record's canonical parameter list breaks any other positional constructor call:

Run: `grep -rn "new PartnerContentResponse(\|new ContentResponse(" api-service/src/main/java api-service/src/test/java`

If any call sites besides the `from()` factories above show up, update them to pass `c.getWatchTimeSeconds()` (or the equivalent) in the new position too.

- [ ] **Step 5: `PartnerController` — top-content endpoint**

Add, after `getContents` and before `getContent` (so the more specific literal path is visually grouped with the collection endpoint it's a variant of — Spring's path matching already prefers `/contents/top` over `/contents/{id}` for that literal URL regardless of declaration order, so this ordering is for readability only, not correctness):

```java
    @Operation(summary = "Get partner's top content by all-time view count")
    @GetMapping("/contents/top")
    public ResponseEntity<java.util.List<PartnerContentResponse>> getTopContent(
            @AuthenticationPrincipal UserDetails principal,
            @RequestParam(defaultValue = "5") int limit) {
        UUID userId = CurrentUser.id(principal);
        Pageable pageable = org.springframework.data.domain.PageRequest.of(
                0, limit, org.springframework.data.domain.Sort.by("viewCount").descending());
        return ResponseEntity.ok(
                partnerService.listContents(userId, ContentStatus.PUBLISHED, null, pageable).getContent());
    }
```

- [ ] **Step 6: Run the full backend test suite**

Run: `cd api-service && ./gradlew test`
Expected: `BUILD SUCCESSFUL`, no failures

- [ ] **Step 7: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/partner/dto/PartnerDashboardResponse.java \
        api-service/src/main/java/com/tinniestudio/api/modules/partner/dto/PartnerContentResponse.java \
        api-service/src/main/java/com/tinniestudio/api/modules/partner/service/PartnerServiceImpl.java \
        api-service/src/main/java/com/tinniestudio/api/modules/content/dto/ContentResponse.java \
        api-service/src/main/java/com/tinniestudio/api/modules/partner/controller/PartnerController.java
git commit -m "feat: surface watch duration on partner dashboard, content responses, and top-content endpoint"
```

---

## Manual verification (after Task 12)

No end-to-end test harness exists for the full Rabbit → Redis → flush → Postgres pipeline in this plan (it would require a running Redis + RabbitMQ + Postgres stack under Testcontainers, which is a larger investment than this feature's scope warrants — flag to the user if this changes). Once all 12 tasks are merged, manually verify against a running `docker-compose` stack:

1. Start the stack, play a video long enough to trigger 3-4 heartbeats (45-60s).
2. `redis-cli keys "watchbuffer:*"` — confirm a key exists with a positive integer value while playing.
3. Wait 60s+, re-run the same command — confirm the key is gone (flushed) and:
   - `SELECT watch_time_seconds FROM contents WHERE id = '<id>';` has increased.
   - `SELECT * FROM content_analytics_hourly WHERE content_id = '<id>';` has a row for the current hour.
   - `SELECT * FROM content_analytics_daily WHERE content_id = '<id>' AND analytics_date = CURRENT_DATE;` has a nonzero `watch_time_seconds`.
4. `curl` the two new hourly endpoints with a valid partner JWT and confirm non-empty, correctly-summed responses.

---

## Self-Review Notes

- **Spec coverage:** running-total column + hourly table (Task 1-2), Content/ContentRepository wiring (Task 3), real daily upsert (Task 4), atomic 3-way write (Task 5), Redis buffer + fail-open (Task 6), 60s flush job with GET+DEL (Task 7), clamped delta computation (Task 8), consumer wiring (Task 9), hourly summaries + real totals (Task 10), hourly endpoints (Task 11), dashboard/content/top-content surfacing (Task 12). All of Section 1/2 of the spec is covered. Section 3 (frontend) and Section 4 (admin, explicitly deferred) belong to the companion frontend plan and a future admin plan respectively — not this one.
- **Type consistency:** `processWatchTimeEvent(UUID, long)` is defined once in Task 5 and called identically from `WatchTimeBufferService` (Task 6, fallback path) and `WatchTimeFlushJob` (Task 7) — verified same signature used in both. `watchedDeltaSeconds` is the exact key name used when publishing (Task 8), reading (Task 9), and testing (Task 8/9 tests) — no drift between `watchedDeltaSeconds` and any alternate spelling.
- **Placeholder scan:** no TBD/TODO; the one explicitly deferred item (full pipeline integration test) is called out in "Manual verification" with a stated reason rather than silently skipped.
