package com.jobai.backend.domain.techcard.service;

import com.jobai.backend.domain.privatejobposting.entity.PrivateJobPosting;
import com.jobai.backend.global.enums.JobCategory;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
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
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class NewJobsCardQueryTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withInitScript("init-pgvector.sql");

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired private EntityManager em;

    @Test
    @DisplayName("신규 공고 카드는 분류된 공고만 세고, 분류를 기다리는 공고(NULL)와 비대상·미분류는 뺀다")
    void countsOnlyClassified() {
        persist("분류됨", JobCategory.BACKEND.getLabel());
        persist("분류 대기", null);
        persist("비대상", "비대상");
        persist("미분류", "미분류");
        em.flush();

        var card = new TechCardService(null, em, null, null, null).generateNewJobsCardBase();

        assertThat(card.relatedJobs()).extracting("title").containsExactly("분류됨");
    }

    private void persist(String title, String category) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        em.persist(PrivateJobPosting.builder().company("toss").sourceJobId(title).title(title).jobCategory(category)
                .isClosed(false).lastSeenAt(now).createdAt(now).updatedAt(now).build());
    }
}
