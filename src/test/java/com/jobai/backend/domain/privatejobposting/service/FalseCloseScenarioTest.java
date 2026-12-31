package com.jobai.backend.domain.privatejobposting.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobai.backend.domain.crawler.service.DeclarativeCrawler;
import com.jobai.backend.domain.crawler.service.JobRecord;
import com.jobai.backend.domain.privatejobposting.entity.PrivateJobPosting;
import com.jobai.backend.domain.privatejobposting.repository.PrivateJobPostingRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 부분 수집 때 공고가 잘못 마감되는지 잰다. 운영과 같은 경로(스펙 로드 → 수집 엔진 → 저장)를 지난다.
 * DB 는 테스트 컨테이너, 채용 사이트는 127.0.0.1 의 가짜 서버다. 운영 DB·외부 사이트·LLM 은 쓰지 않는다.
 *
 * <p>모든 상황은 300건이 열린 상태에서 시작한다. 판정 기준:
 * <ul>
 *   <li>잘못 마감: 사이트에는 열려 있는데 어느 날이든 DB 에서 마감된 적이 있는 공고 수</li>
 *   <li>마감 못 함: 마지막 날 사이트에서는 끝났는데 DB 에는 열려 있는 공고 수</li>
 *   <li>늦어진 일수: 끝난 공고가 사이트에서 사라진 날부터 마감될 때까지 가장 오래 걸린 날 수. 마감된 것이 없으면 -</li>
 * </ul>
 *
 * <p>예상 결과는 고치기 전에 정했다. 순서는 [수정 전, 1번, 1+2번, 1+2+3번] 이고 형식은 "잘못 마감/마감 못 함/늦어진 일수".
 * 다섯 번째는 "4번 = 쪽 번호 방식 명세에 적힌 size 보다 적은 한 쪽이면 끝까지 받은 것으로 본다" 까지 더한 것.
 * 쪽 번호 방식의 가짜 명세에는 size 를 적는다. 4번 전에는 이 값을 읽지 않으므로 앞 단계 결과에 영향이 없다.
 * 1번 = 미완료 수집이면 마감 안 함, 2번 = 이틀 연속 안 보이면 마감, 3번 = offset 이동량 수정.
 * 환경변수 FALSE_CLOSE_STAGE(0~4, 기본 4)로 비교할 단계를 고른다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(FalseCloseScenarioTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)   // 저장 코드가 실제로 커밋하게 한다
@Testcontainers(disabledWithoutDocker = true)
class FalseCloseScenarioTest {

    /** 한 번에 전부(ALL), 100건씩 쪽 번호(PAGE), 5건씩 60쪽(PAGE5), 한 쪽에 500건까지라 늘 한 쪽(SINGLE), size 를 안 적은 offset 20건씩(OFFSET). _TOTAL 은 응답에 총건수가 있다. */
    enum Site { ALL, ALL_TOTAL, PAGE, PAGE_TOTAL, PAGE5, OFFSET, SINGLE }

    /** alive: 사이트에 실제로 열린 수, served: 사이트가 실제로 준 수, emptyPage/errorPage: 고장 난 쪽(0=없음), sameDay: 앞 수집과 같은 날 */
    record Day(int alive, int served, int emptyPage, int errorPage, boolean sameDay) {
        static Day of(int alive, int served) { return new Day(alive, served, 0, 0, false); }
        static Day ok(int alive) { return of(alive, alive); }
        static Day empty(int alive, int page) { return new Day(alive, alive, page, 0, false); }
        static Day error(int alive, int page) { return new Day(alive, alive, 0, page, false); }
        Day again() { return new Day(alive, served, emptyPage, errorPage, true); }
    }

    /** expired: 끝 30건의 마감일이 처음부터 지나 있음 */
    record Case(String name, Site site, boolean expired, List<Day> days, List<String> expected) {
        @Override public String toString() { return name; }
    }

    private static Case c(String name, Site site, List<Day> days, String... expected) {
        return new Case(name, site, name.contains("마감일 지남"), days, List.of(expected));
    }

    static Stream<Case> cases() {
        Day full = Day.ok(300), partial = Day.of(300, 270);
        return Stream.of(
                // 기존 8개 상황. 응답만 봐서는 일부인지 알 수 없는 경우
                c("0건 수집", Site.ALL, List.of(Day.of(300, 0)), "0/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("1건만 수집", Site.ALL, List.of(Day.of(300, 1)), "299/0/-", "299/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("30건만 수집", Site.ALL, List.of(Day.of(300, 30)), "270/0/-", "270/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("150건만 수집", Site.ALL, List.of(Day.of(300, 150)), "150/0/-", "150/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("270건만 수집", Site.ALL, List.of(partial), "30/0/-", "30/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("300건 전체 수집", Site.ALL, List.of(full), "0/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("정상: 270건만 남음", Site.ALL, List.of(Day.ok(270)), "0/0/0", "0/0/0", "0/30/-", "0/30/-", "0/30/-"),
                c("정상: 모두 끝나 0건", Site.ALL, List.of(Day.ok(0)), "0/300/-", "0/300/-", "0/300/-", "0/300/-", "0/300/-"),
                // 지난번에 함께 잰 상황
                c("정상: 30건만 남음", Site.ALL, List.of(Day.ok(30)), "0/0/0", "0/0/0", "0/270/-", "0/270/-", "0/270/-"),
                c("270건 남았는데 150건만 수집", Site.ALL, List.of(Day.of(270, 150)), "120/0/0", "120/0/0", "0/30/-", "0/30/-", "0/30/-"),
                c("마감일 지남, 사이트에 남아 있음", Site.ALL, List.of(Day.of(270, 300)), "0/30/-", "0/30/-", "0/30/-", "0/30/-", "0/30/-"),
                c("마감일 지남, 사이트에서 사라짐", Site.ALL, List.of(Day.ok(270)), "0/0/0", "0/0/0", "0/0/0", "0/0/0", "0/0/0"),
                // 기존 가짜 사이트 3개 상황과 비교용 정상·오류
                c("2쪽이 빈 응답, 총건수 없음", Site.PAGE, List.of(Day.empty(300, 2)), "200/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("60쪽인데 50쪽 상한", Site.PAGE5, List.of(full), "50/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("offset 에 size 없음", Site.OFFSET, List.of(full), "240/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("정상 3쪽", Site.PAGE, List.of(full), "0/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("2쪽이 500 오류", Site.PAGE, List.of(Day.error(300, 2)), "0/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                // 추가: 첫날 부분, 다음 날 전체
                c("첫날 270건, 다음 날 전체", Site.ALL, List.of(partial, full), "30/0/-", "30/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("270건, 전체, 270건", Site.ALL, List.of(partial, full, partial), "30/0/-", "30/0/-", "0/0/-", "0/0/-", "0/0/-"),
                // 추가: 연속 부분 수집. 알아볼 단서가 없으면 끝까지 고쳐도 못 막는다
                c("이틀 연속 270건", Site.ALL, List.of(partial, partial), "30/0/-", "30/0/-", "30/0/-", "30/0/-", "30/0/-"),
                c("이틀 연속 270건, 총건수 있음", Site.ALL_TOTAL, List.of(partial, partial), "30/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("같은 날 두 번 270건", Site.ALL, List.of(partial, partial.again()), "30/0/-", "30/0/-", "0/0/-", "0/0/-", "0/0/-"),
                // 추가: 끝난 공고가 며칠 뒤에 마감되는지
                c("30건 끝남, 3일", Site.ALL, List.of(Day.ok(270), Day.ok(270), Day.ok(270)), "0/0/0", "0/0/0", "0/0/1", "0/0/1", "0/0/1"),
                c("30건 끝남, 둘째 날 2쪽이 빈 응답", Site.PAGE, List.of(Day.ok(270), Day.empty(270, 2), Day.ok(270)), "170/0/0", "0/0/0", "0/0/2", "0/0/2", "0/0/2"),
                c("30건 끝남, offset 에 size 없음, 3일", Site.OFFSET, List.of(Day.ok(270), Day.ok(270), Day.ok(270)), "210/0/0", "0/30/-", "0/30/-", "0/0/1", "0/0/1"),
                c("100건 끝나 딱 2쪽, 총건수 없음, 5일", Site.PAGE, List.of(Day.ok(200), Day.ok(200), Day.ok(200), Day.ok(200), Day.ok(200)), "0/0/0", "0/100/-", "0/100/-", "0/100/-", "0/100/-"),
                c("100건 끝나 딱 2쪽, 총건수 있음, 3일", Site.PAGE_TOTAL, List.of(Day.ok(200), Day.ok(200), Day.ok(200)), "0/0/0", "0/0/0", "0/0/1", "0/0/1", "0/0/1"),
                // 추가: 중간 쪽이 빈 응답
                c("이틀 연속 2쪽이 빈 응답, 총건수 없음", Site.PAGE, List.of(Day.empty(300, 2), Day.empty(300, 2)), "200/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("마지막 쪽이 빈 응답, 총건수 없음", Site.PAGE, List.of(Day.empty(300, 3)), "100/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                c("2쪽이 빈 응답, 총건수 있음", Site.PAGE_TOTAL, List.of(Day.empty(300, 2)), "200/0/-", "0/0/-", "0/0/-", "0/0/-", "0/0/-"),
                // 추가: 한 쪽을 덜 준 상태. 0~2단계는 재지 않는다
                c("한 쪽뿐인데 이틀 연속 270건만 줌", Site.SINGLE, List.of(partial, partial), "", "", "", "0/0/-", "30/0/-"),
                c("한 쪽뿐인데 하루만 270건을 줌", Site.SINGLE, List.of(partial, full), "", "", "", "0/0/-", "0/0/-"),
                c("마지막 쪽을 이틀 연속 30건 덜 줌", Site.PAGE, List.of(partial, partial), "", "", "", "30/0/-", "30/0/-"),
                c("한 쪽뿐, 30건 끝남, 3일", Site.SINGLE, List.of(Day.ok(270), Day.ok(270), Day.ok(270)), "", "", "", "0/30/-", "0/0/1"));
    }

    private static final String COMPANY = "fakesite";
    private static final int STAGE = Integer.parseInt(System.getenv().getOrDefault("FALSE_CLOSE_STAGE", "4"));
    private static final List<String> TABLE = new ArrayList<>();
    private static HttpServer server;
    private static Path spec;
    private static volatile Site site;
    private static volatile Day today;
    private static volatile boolean expired;

    @TestConfiguration
    @ComponentScan(basePackageClasses = {PrivateJobCollectService.class, DeclarativeCrawler.class})
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean RestClient.Builder restClientBuilder() { return RestClient.builder(); }
        @Bean MeterRegistry meterRegistry() { return new SimpleMeterRegistry(); }
    }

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
    @Autowired private PrivateJobCollectService collectService;
    @Autowired private PrivateJobPostingService postingService;
    @Autowired private CrawlStatusRecorder statusRecorder;
    @Autowired private PrivateJobPostingRepository repository;
    @Autowired private JdbcTemplate jdbc;

    @BeforeAll
    static void startSite() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jobs", FalseCloseScenarioTest::serve);
        server.start();
        spec = Path.of(FalseCloseScenarioTest.class.getClassLoader().getResource("specs/mismatch.yaml").toURI())
                .resolveSibling(COMPANY + ".yaml");
    }

    @AfterAll
    static void stopSite() throws IOException {
        server.stop(0);
        Files.deleteIfExists(spec);
        String text = "| 상황 | 잘못 마감 | 마감 못 함 | 늦어진 일수 | 예상과 |\n|---|---:|---:|---:|---|\n" + String.join("\n", TABLE) + "\n";
        Files.createDirectories(Path.of("build"));
        Files.writeString(Path.of("build", "false-close-stage" + STAGE + ".md"), text);
        System.out.println(text);
    }

    @BeforeEach
    void clean() {
        for (String table : tables()) jdbc.execute("DELETE FROM " + table);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void scenario(Case c) throws Exception {
        expired = c.expired();
        site = Site.ALL;
        today = Day.ok(300);
        writeSpec();
        collectService.collectAndSave(COMPANY);
        assertThat(repository.findAllByCompany(COMPANY)).hasSize(300).noneMatch(PrivateJobPosting::isClosed);

        site = c.site();
        writeSpec();
        Set<Integer> falseClosed = new HashSet<>();
        Map<Integer, Integer> endedOn = new HashMap<>(), closedOn = new HashMap<>();
        int day = 0, missed = 0;
        for (Day d : c.days()) {
            today = d;
            if (!d.sameDay()) {
                day++;
                passOneDay();
            }
            try {
                collectService.collectAndSave(COMPANY);
            } catch (RuntimeException e) {
                assertThat(d.errorPage()).as("뜻밖의 수집 실패: " + e).isPositive();
            }
            missed = 0;
            for (PrivateJobPosting p : repository.findAllByCompany(COMPANY)) {
                int id = Integer.parseInt(p.getSourceJobId());
                if (id < d.alive()) {
                    if (p.isClosed()) falseClosed.add(id);
                    continue;
                }
                endedOn.putIfAbsent(id, day);
                if (p.isClosed()) closedOn.putIfAbsent(id, day); else missed++;
            }
        }
        String delay = closedOn.keySet().stream().filter(endedOn::containsKey)
                .map(id -> closedOn.get(id) - endedOn.get(id)).max(Integer::compare).map(String::valueOf).orElse("-");
        String actual = falseClosed.size() + "/" + missed + "/" + delay;
        String expected = c.expected().get(STAGE);
        TABLE.add("| " + c.name() + " | " + actual.replace("/", " | ") + " | " + (actual.equals(expected) ? "같음" : "다름 " + expected) + " |");
        assertThat(actual).as(c.name() + " (잘못 마감/마감 못 함/늦어진 일수)").isEqualTo(expected);
    }

    /** 꺼진 회사는 사이트에 접속하지 않고, 이미 열린 공고도 그대로 둔다. 다른 회사 수집의 영향도 받지 않는다. */
    @Test
    void disabledCompanyKeepsPostings() throws Exception {
        List<JobRecord> records = new ArrayList<>();
        for (int i = 0; i < 53; i++) {
            JobRecord r = new JobRecord();
            r.put("job_id", "a" + i);
            r.put("title", "공고 " + i);
            records.add(r);
        }
        postingService.saveAll("ably", records, true);
        DeclarativeCrawler crawler = mock(DeclarativeCrawler.class);   // 꺼지지 않았더라도 실제 사이트로 나가지 않게 한다
        PrivateJobCollectService ably = new PrivateJobCollectService(crawler, postingService, jobClassifier, statusRecorder);
        expired = false;
        site = Site.ALL;
        today = Day.ok(300);
        writeSpec();

        for (int day = 0; day < 5; day++) {
            passOneDay();
            assertThat(ably.collectAndSave("ably").getClosedCount()).isZero();
            collectService.collectAndSave(COMPANY);
        }

        verifyNoInteractions(crawler);
        assertThat(repository.findAllByCompany("ably")).hasSize(53)
                .allMatch(p -> !p.isClosed() && p.getMissingCount() == 0);
    }

    /** 저장된 날짜를 하루 앞당겨 하루가 지난 것처럼 만든다. 공고 마감일은 사이트가 주는 값이라 그대로 둔다. */
    private void passOneDay() {
        for (String table : tables()) {
            for (String column : jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name = ? AND column_name <> 'deadline'"
                    + " AND (data_type = 'date' OR data_type LIKE 'timestamp%')", String.class, table)) {
                jdbc.execute("UPDATE " + table + " SET " + column + " = " + column + " - INTERVAL '1 day'");
            }
        }
    }

    private List<String> tables() {
        return jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'"
                + " AND table_name IN ('private_job_postings', 'private_crawl_status')", String.class);
    }

    private static void writeSpec() throws IOException {
        String pagination = switch (site) {
            case ALL, ALL_TOTAL -> "{type: none}";
            case PAGE, PAGE_TOTAL, PAGE5, SINGLE -> "{type: page_number, param: page, start: 1, size: " + pageSize() + "}";
            case OFFSET -> "{type: offset, param: from, start: 0}";
        };
        Files.writeString(spec, """
                company: %s
                source_type: json
                list: {url: "http://127.0.0.1:%d/jobs", response_path: data.list}
                pagination: %s
                fields: {job_id: id, title: title, description: body, deadline: due}
                """.formatted(COMPANY, server.getAddress().getPort(), pagination));
    }

    private static int pageSize() {
        return switch (site) { case ALL, ALL_TOTAL -> today.served(); case PAGE, PAGE_TOTAL -> 100; case PAGE5 -> 5; case OFFSET -> 20; case SINGLE -> 500; };
    }

    private static void serve(HttpExchange ex) throws IOException {
        String query = ex.getRequestURI().getQuery();
        int value = query == null ? 1 : Integer.parseInt(query.replaceAll("\\D", ""));
        int size = pageSize();
        int from = site == Site.OFFSET ? value : (value - 1) * size;
        int listed = site.name().startsWith("ALL") ? Math.max(today.alive(), today.served()) : today.served();
        boolean error = site != Site.OFFSET && value == today.errorPage();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = from; i < Math.min(from + size, listed) && (today.emptyPage() == 0 || value != today.emptyPage()); i++) {
            Map<String, Object> row = new HashMap<>(Map.of("id", i, "title", "공고 " + i, "body", "본문 " + i));
            if (expired && i >= 270) row.put("due", "2020-01-31");
            rows.add(row);
        }
        Map<String, Object> data = new HashMap<>(Map.of("list", rows));
        if (site.name().endsWith("_TOTAL")) data.put("paging", Map.of("totalCount", listed));
        byte[] body = new ObjectMapper().writeValueAsString(Map.of("data", data)).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(error ? 500 : 200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}
