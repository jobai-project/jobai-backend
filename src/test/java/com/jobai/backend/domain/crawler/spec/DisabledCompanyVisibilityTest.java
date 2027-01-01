package com.jobai.backend.domain.crawler.spec;

import com.jobai.backend.domain.home.repository.HomeJobCandidateRepository;
import com.jobai.backend.domain.matching.entity.PrivateMatchScore;
import com.jobai.backend.domain.matching.repository.PrivateMatchScoreRepository;
import com.jobai.backend.domain.member.entity.Member;
import com.jobai.backend.domain.member.entity.Resumes;
import com.jobai.backend.domain.privatejobposting.entity.PrivateJobPosting;
import com.jobai.backend.domain.privatejobposting.repository.PrivateJobPostingRepository;
import com.jobai.backend.domain.scrap.entity.MemberScrapHistory;
import com.jobai.backend.domain.scrap.repository.MemberScrapHistoryRepository;
import com.jobai.backend.domain.search.dto.SearchCondition;
import com.jobai.backend.domain.search.entity.JobEmbedding;
import com.jobai.backend.global.enums.JobSource;
import com.jobai.backend.domain.search.repository.JobSearchRepository;
import com.jobai.backend.domain.search.repository.VectorSearchRepository;
import com.jobai.backend.domain.techcard.service.TechCardService;
import com.jobai.backend.global.enums.JobCategory;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 수집을 끈 회사의 공고가 목록에서 빠지고, 스크랩 목록과 상세에서는 보이는지 실제 PostgreSQL(테스트 컨테이너)에서 확인한다. */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({HomeJobCandidateRepository.class, JobSearchRepository.class, VectorSearchRepository.class})
@Testcontainers(disabledWithoutDocker = true)
class DisabledCompanyVisibilityTest {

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

    private static final String EMAIL = "visibility@jobai.com";

    @Autowired private EntityManager em;
    @Autowired private HomeJobCandidateRepository home;
    @Autowired private JobSearchRepository search;
    @Autowired private VectorSearchRepository vector;
    @Autowired private PrivateJobPostingRepository postings;
    @Autowired private PrivateMatchScoreRepository scores;
    @Autowired private MemberScrapHistoryRepository scraps;

    private Long resumeId;
    private Long hiddenId;
    private Long shownId;

    /** 회사 이름만 다른 공고 두 개 */
    @BeforeEach
    void setUp() {
        Member member = Member.builder().email(EMAIL).build();
        em.persist(member);
        Resumes resume = Resumes.builder().member(member).originalFilename("r.pdf").isActive(true).updatedAt(LocalDate.now()).build();
        em.persist(resume);
        resumeId = resume.getId();
        hiddenId = persist("ably", member, resume);
        shownId = persist("toss", member, resume);
        em.flush();
        em.clear();
    }

    private Long persist(String company, Member member, Resumes resume) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        PrivateJobPosting p = PrivateJobPosting.builder().company(company).sourceJobId("1").title("백엔드 개발자").location("서울")
                .employmentType("정규직").jobCategory(JobCategory.BACKEND.getLabel()).deadline(LocalDate.now().plusDays(7))
                .isClosed(false).lastSeenAt(now).createdAt(now).updatedAt(now).build();
        em.persist(p);
        em.persist(JobEmbedding.builder().source(JobSource.PRIVATE).sourceId(p.getId()).embedding(unitVector()).embeddingText("t").build());
        em.persist(PrivateMatchScore.builder().member(member).resume(resume).privateJobPosting(p).score(90).build());
        em.persist(MemberScrapHistory.builder().member(member).source("PRIVATE").sourceId(p.getId()).build());
        return p.getId();
    }

    private static float[] unitVector() {
        float[] v = new float[768];
        v[0] = 1;
        return v;
    }

    /** 화면별로 보이는 공고 수 */
    private Map<String, Long> visible() {
        SearchCondition all = new SearchCondition(null, null, null, null, null, null, SearchCondition.METHOD_KEYWORD, null, List.of(), List.of());
        PageRequest page = PageRequest.of(0, 10);
        Map<String, Long> n = new LinkedHashMap<>();
        n.put("홈 최신", (long) home.findLatestPrivateCandidates(null, null, null, null, 10).size());
        n.put("홈 최신 개수", home.countLatestPrivateCandidates(null, null, null, null));
        n.put("홈 추천", (long) home.findScoredPrivateCandidates(resumeId, null, null, 10).size());
        n.put("홈 추천 개수", home.countScoredPrivateCandidates(resumeId, null, null));
        n.put("홈 후보", (long) home.findPrivateCandidates(null, null, 10).size());
        n.put("홈 신규 공고 카드", (long) new TechCardService(null, em, null, null, null).generateNewJobsCardBase().relatedJobs().size());
        n.put("검색", (long) search.searchPrivate(all, 0, 10).size());
        n.put("검색 개수", search.countPrivate(all));
        n.put("벡터 검색", (long) vector.searchPrivateByVector(unitVector(), 0.5, all, 0, 10).size());
        n.put("벡터 검색 개수", vector.countPrivateByVector(unitVector(), 0.5, all));
        n.put("매칭 대상", (long) postings.findActiveByValidCategories(JobCategory.matchTargetLabels()).size());
        n.put("매칭 알림", (long) scores.findNotificationTargets(resumeId, 70, LocalDateTime.now().minusDays(1)).size());
        n.put("인기 스크랩", (long) scraps.findPopularPrivateScraps(page).size());
        n.put("마감 임박", (long) scraps.findUpcomingPrivateDeadlineScraps(EMAIL, LocalDate.now(), page).size());
        return n;
    }

    @Test
    @DisplayName("수집을 끈 회사는 목록에서 빠지고, 회사가 켜져 있으면 같은 공고가 보인다")
    void hidesDisabledCompanyFromLists() {
        assertThat(DisabledCompanies.names()).contains("ably").doesNotContain("toss", "nhn");
        assertThat(visible()).allSatisfy((screen, count) -> assertThat(count).as(screen).isEqualTo(1));
        assertThat(search.searchPrivate(new SearchCondition(null, null, null, null, null, null, SearchCondition.METHOD_KEYWORD, null,
                List.of(), List.of()), 0, 10)).extracting(j -> j.id()).containsExactly(shownId);

        em.createNativeQuery("UPDATE private_job_postings SET company = 'openco' WHERE company = 'ably'").executeUpdate();
        em.clear();
        assertThat(visible()).allSatisfy((screen, count) -> assertThat(count).as(screen).isEqualTo(2));
    }

    @Test
    @DisplayName("스크랩 목록과 상세가 쓰는 조회에는 그대로 보이고 데이터도 남아 있다")
    void keepsScrapListAndDetail() {
        assertThat(home.findPrivateCandidatesByIds(List.of(hiddenId, shownId))).hasSize(2);
        assertThat(postings.findById(hiddenId)).get().matches(p -> !p.isClosed());
        assertThat(scores.findByResumeIdAndPrivateJobPostingIdIn(resumeId, List.of(hiddenId))).hasSize(1);
    }

    @Test
    @DisplayName("끈 회사가 없거나 읽을 수 없는 스펙이 있어도 조회 조건에 쓸 목록이 비지 않는다")
    void listIsNeverEmpty(@TempDir Path dir) throws Exception {
        String pattern = dir.toUri() + "*.yaml";
        assertThat(DisabledCompanies.load(pattern)).containsExactly("");
        Files.writeString(dir.resolve("a.yaml"), "company: a\n");
        Files.writeString(dir.resolve("broken.yaml"), "company: b\n  x: [\n");
        assertThat(DisabledCompanies.load(pattern)).containsExactly("");
        Files.writeString(dir.resolve("c.yaml"), "company: c\nenabled: false\n");
        assertThat(DisabledCompanies.load(pattern)).containsExactly("", "c");
    }
}
