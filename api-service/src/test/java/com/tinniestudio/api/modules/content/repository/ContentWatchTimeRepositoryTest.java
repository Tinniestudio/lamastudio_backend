package com.tinniestudio.api.modules.content.repository;

import com.tinniestudio.api.modules.contenttype.repository.ContentTypeRepository;
import com.tinniestudio.api.shared.entity.Content;
import com.tinniestudio.api.shared.entity.ContentType;
import com.tinniestudio.api.shared.entity.DomainEnums.ContentStatus;
import com.tinniestudio.api.shared.entity.DomainEnums.MainCategory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.AutoConfigureTestEntityManager;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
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
@AutoConfigureTestEntityManager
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
    @Autowired private TestEntityManager testEntityManager;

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

        // The bulk JPQL UPDATE above doesn't refresh the already-managed `saved` entity still
        // cached in this test's persistence context, so a plain findById would return the stale
        // pre-update value. Clear the first-level cache so the re-read below hits the database.
        testEntityManager.clear();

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
