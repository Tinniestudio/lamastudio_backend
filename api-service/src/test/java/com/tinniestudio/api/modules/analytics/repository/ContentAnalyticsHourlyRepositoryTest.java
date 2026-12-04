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
