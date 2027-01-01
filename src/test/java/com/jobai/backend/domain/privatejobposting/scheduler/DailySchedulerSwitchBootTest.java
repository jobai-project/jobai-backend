package com.jobai.backend.domain.privatejobposting.scheduler;

import com.jobai.backend.domain.search.service.KeywordMatcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DAILY_SCHEDULER_ENABLED 를 켜든 끄든 앱이 떠야 한다.
 *
 * <p>테스트용 application.yaml 이 아니라 운영 설정 파일을 읽어, 환경변수 이름부터 실제와 같게 확인한다.
 * 예약 작업이 테스트 도중 실행되지 않도록 cron 은 모두 끈다({@code -}).</p>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.config.location=file:src/main/resources/application.yaml",
                "management.server.port=0",
                "DAILY_SCHEDULER_CRON=-",
                "PUBLIC_JOB_SYNC_CRON=-",
                "TECHCARD_SCHEDULER_CRON=-",
                "SEARCH_EMBEDDING_ENABLED=false",
                "SEARCH_QUERY_EXPAND_ENABLED=false",
                "SEARCH_RERANK_ENABLED=false",
                "SES_FROM_EMAIL=",
                "ANTHROPIC_API_KEY=dummy",
                "AI_SERVER_BASE_URL=http://127.0.0.1:9",
                "S3_BUCKET_NAME=dummy",
                "AWS_REGION=ap-northeast-2",
                "JWT_SECRET=test-jwt-secret-key-must-be-at-least-32-bytes-long"
        })
@ActiveProfiles("prod")
@Testcontainers(disabledWithoutDocker = true)
class DailySchedulerSwitchBootTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    /** 형태소 사전을 띄우면 테스트 JVM 의 기본 메모리를 넘는다. 스케줄러와는 관계없다. */
    @MockitoBean
    private KeywordMatcher keywordMatcher;

    @DynamicPropertySource
    static void connect(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("REDIS_HOST", REDIS::getHost);
        registry.add("REDIS_PORT", () -> REDIS.getMappedPort(6379));
        registry.add("REDIS_PASSWORD", () -> "");
    }

    @Nested
    @DirtiesContext
    @TestPropertySource(properties = "DAILY_SCHEDULER_ENABLED=true")
    class On {
        @Test
        @DisplayName("켜면 앱이 뜨고 요청에 응답한다")
        void boots(@Autowired TestRestTemplate http, @Autowired DailyJobScheduler scheduler) {
            assertThat(ReflectionTestUtils.getField(scheduler, "scheduleEnabled")).isEqualTo(true);
            assertThat(http.getForEntity("/api/v1/home/latest-jobs", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    @Nested
    @DirtiesContext
    @TestPropertySource(properties = "DAILY_SCHEDULER_ENABLED=false")
    class Off {
        @Test
        @DisplayName("꺼도 앱이 뜨고 요청에 응답한다")
        void boots(@Autowired TestRestTemplate http, @Autowired DailyJobScheduler scheduler) {
            assertThat(ReflectionTestUtils.getField(scheduler, "scheduleEnabled")).isEqualTo(false);
            assertThat(http.getForEntity("/api/v1/home/latest-jobs", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }
}
