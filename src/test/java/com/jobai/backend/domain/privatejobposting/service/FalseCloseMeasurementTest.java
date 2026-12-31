package com.jobai.backend.domain.privatejobposting.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobai.backend.domain.crawler.service.DeclarativeCrawler;
import com.jobai.backend.domain.crawler.service.JobRecord;
import com.jobai.backend.domain.crawler.spec.CrawlSpec;
import com.jobai.backend.domain.privatejobposting.entity.PrivateJobPosting;
import com.jobai.backend.domain.privatejobposting.repository.PrivateJobPostingRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 부분 수집 때 잘못 마감되는 공고 수를 현재 코드로 잰다. 고치기 전 값을 남기는 측정이며, 좋은 동작이라는 뜻이 아니다.
 * DB 는 테스트용 컨테이너, 채용 사이트는 127.0.0.1 의 가짜 서버다. 운영 DB·외부 사이트·LLM 은 쓰지 않는다.
 */
@Tag("measurement")
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PrivateJobPostingService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)   // saveAll 이 실제로 커밋하게 한다
@Testcontainers(disabledWithoutDocker = true)
class FalseCloseMeasurementTest {

    private static final int OPEN = 300;
    private static final String COMPANY = "fakesite";
    private static final List<String> TABLE = new ArrayList<>();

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

    @MockitoBean private JobClassifier jobClassifier;   // LLM 분류는 부르지 않는다
    @Autowired private PrivateJobPostingService service;
    @Autowired private PrivateJobPostingRepository repository;

    @BeforeEach
    void open300() {
        repository.deleteAllInBatch();
        service.saveAll(COMPANY, records(OPEN));
        assertThat(repository.findAllByCompany(COMPANY)).hasSize(OPEN).noneMatch(PrivateJobPosting::isClosed);
    }

    @AfterAll
    static void print() {
        System.out.println("MEASURE| 상황 | 수집 | 실제로 열린 공고 | 잘못 마감 | 마감 못 함 | 다음 정상 수집 뒤 잘못 마감 |");
        TABLE.forEach(System.out::println);
    }

    /** collected: 이번에 모은 수, alive: 사이트에 실제로 남은 수 */
    @ParameterizedTest
    @CsvSource({
            "수집 실패 0건, 0, 300", "부분 수집 1건, 1, 300", "부분 수집 30건, 30, 300", "부분 수집 150건, 150, 300",
            "부분 수집 270건, 270, 300", "전체 수집 300건, 300, 300",
            "정상: 270건만 남음, 270, 270", "정상: 모두 끝나 0건, 0, 0", "정상: 30건만 남음, 30, 30",
            "270건 남았는데 150건만 수집, 150, 270"})
    void saveAllOnly(String name, int collected, int alive) {
        service.saveAll(COMPANY, records(collected));
        measure(name, collected, alive);
    }

    /** 실제 수집 엔진이 가짜 사이트에서 일부만 가져오는 경로. 사이트에는 300건이 모두 열려 있다. */
    @ParameterizedTest
    @CsvSource({
            "HTTP: 정상 3쪽,                 page_number, page, 100, 100, none",
            "HTTP: 2쪽이 빈 200 응답,        page_number, page, 100, 100, empty",
            "HTTP: 2쪽이 500 오류,           page_number, page, 100, 100, error",
            "HTTP: 60쪽인데 50쪽 상한,       page_number, page, 5,   5,   none",
            "HTTP: offset 에 size 없음(20씩), offset,     from, 20,  0,   none"})
    void throughCrawler(String name, String type, String param, int siteSize, int specSize, String fault) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jobs", ex -> {
            int v = Integer.parseInt(ex.getRequestURI().getQuery().replaceAll(".*" + param + "=(\\d+).*", "$1"));
            int from = "offset".equals(type) ? v : (v - 1) * siteSize;
            boolean broken = v == 2 && !"none".equals(fault);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (int i = from; i < Math.min(from + siteSize, OPEN) && !broken; i++) rows.add(row(i));
            byte[] body = new ObjectMapper().writeValueAsString(Map.of("list", rows)).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(broken && "error".equals(fault) ? 500 : 200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        int collected = 0;
        String shown = name;
        try {
            Map<String, Object> pagination = new HashMap<>(Map.of("type", type, "param", param, "start", "offset".equals(type) ? 0 : 1));
            if (specSize > 0) pagination.put("size", specSize);
            CrawlSpec spec = new ObjectMapper().convertValue(Map.of(
                    "company", COMPANY, "source_type", "json",
                    "list", Map.of("url", "http://127.0.0.1:" + server.getAddress().getPort() + "/jobs", "response_path", "list"),
                    "pagination", pagination,
                    "fields", Map.of("job_id", "id", "title", "title", "description", "body")), CrawlSpec.class);
            List<JobRecord> got = new DeclarativeCrawler(RestClient.builder(), new ObjectMapper()).collect(spec);
            collected = got.size();
            service.saveAll(COMPANY, got);
        } catch (Exception e) {
            shown += " (예외로 저장 안 함: " + e.getClass().getSimpleName() + ")";
        } finally {
            server.stop(0);
        }
        measure(shown, collected, OPEN);
    }

    @Test
    void pastDeadlineStillListed() {
        List<JobRecord> next = records(OPEN);
        next.subList(270, OPEN).forEach(r -> r.put("deadline", "2020-01-31"));
        service.saveAll(COMPANY, next);
        measure("300건 수집, 그중 30건은 마감일이 지남", OPEN, 270);
    }

    private void measure(String name, int collected, int alive) {
        long falseClosed = count(alive, true);
        long missed = repository.findAllByCompany(COMPANY).stream().filter(p -> !p.isClosed() && index(p) >= alive).count();
        String after = "-";
        if (alive == OPEN) {
            service.saveAll(COMPANY, records(OPEN));
            after = String.valueOf(count(alive, true));
        }
        TABLE.add("MEASURE| " + String.join(" | ", name, "" + collected, "" + alive, "" + falseClosed, "" + missed, after) + " |");
    }

    private long count(int alive, boolean closed) {
        return repository.findAllByCompany(COMPANY).stream().filter(p -> p.isClosed() == closed && index(p) < alive).count();
    }

    private static int index(PrivateJobPosting p) { return Integer.parseInt(p.getSourceJobId()); }

    private static Map<String, Object> row(int i) {
        return Map.of("id", i, "title", "공고 " + i, "body", "본문 " + i);
    }

    private static List<JobRecord> records(int n) {
        return new ArrayList<>(IntStream.range(0, n).mapToObj(i -> {
            JobRecord r = new JobRecord();
            r.put("job_id", i);
            r.put("title", "공고 " + i);
            r.put("description", "본문 " + i);
            return r;
        }).toList());
    }
}
