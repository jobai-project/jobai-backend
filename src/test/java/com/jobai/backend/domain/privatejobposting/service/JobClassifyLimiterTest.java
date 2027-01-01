package com.jobai.backend.domain.privatejobposting.service;

import com.jobai.backend.domain.privatejobposting.repository.JobClassifyUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 하루 상한을 실제 PostgreSQL(테스트 컨테이너)에서 확인한다. LLM 은 부르지 않는다. */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class JobClassifyLimiterTest {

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

    @Autowired private JobClassifyUsageRepository repository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clean() {
        repository.deleteAll();
    }

    private int calls() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(calls), 0) FROM job_classify_usage", Integer.class);
    }

    @Test
    @DisplayName("동시에 불러도 상한만큼만 허락하고, 재시작해도 이어서 세며, 날이 바뀌면 다시 허락한다")
    void allowsUpToLimitPerDay() {
        long allowed = IntStream.range(0, 300).parallel()
                .filter(i -> new JobClassifyLimiter(repository, 100).tryAcquire()).count();

        assertThat(allowed).isEqualTo(100);
        assertThat(calls()).isEqualTo(100);
        assertThat(new JobClassifyLimiter(repository, 100).tryAcquire()).isFalse();

        jdbc.execute("UPDATE job_classify_usage SET call_date = call_date - 1");
        assertThat(new JobClassifyLimiter(repository, 100).tryAcquire()).isTrue();
    }

    @Test
    @DisplayName("바깥 트랜잭션이 되돌려져도 쓴 호출 수는 남는다")
    void survivesOuterRollback() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(new JobClassifyLimiter(repository, 100).tryAcquire()).isTrue();
            status.setRollbackOnly();
        });
        assertThat(calls()).isEqualTo(1);
    }

    @Test
    @DisplayName("상한이 0 이거나 호출 수를 기록하지 못하면 허락하지 않는다")
    void failsClosed() {
        assertThat(new JobClassifyLimiter(repository, 0).tryAcquire()).isFalse();
        JobClassifyUsageRepository broken = mock(JobClassifyUsageRepository.class);
        when(broken.addCallWithin(any(), anyInt())).thenThrow(new DataAccessResourceFailureException("DB 오류"));
        assertThat(new JobClassifyLimiter(broken, 100).tryAcquire()).isFalse();
    }
}
