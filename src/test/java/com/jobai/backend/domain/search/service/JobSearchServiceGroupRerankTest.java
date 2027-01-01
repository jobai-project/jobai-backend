package com.jobai.backend.domain.search.service;

import com.jobai.backend.domain.matching.repository.PrivateMatchScoreRepository;
import com.jobai.backend.domain.matching.repository.PublicMatchScoreRepository;
import com.jobai.backend.domain.member.repository.ResumesRepository;
import com.jobai.backend.domain.search.dto.JobSearchResponse;
import com.jobai.backend.domain.search.dto.JobSearchResponse.JobSummary;
import com.jobai.backend.domain.search.dto.QueryExpansionResult;
import com.jobai.backend.domain.search.dto.RequirementGroup;
import com.jobai.backend.domain.search.dto.SearchCondition;
import com.jobai.backend.domain.search.repository.JobSearchRepository;
import com.jobai.backend.domain.search.repository.VectorSearchRepository;
import com.jobai.backend.domain.search.repository.VectorSearchRepository.ScoredJob;
import com.jobai.backend.domain.search.service.KeywordMatcher.MatchResult;
import com.jobai.backend.global.ai.client.AiRerankClient;
import com.jobai.backend.global.ai.dto.RerankRequest;
import com.jobai.backend.global.ai.dto.RerankResponse;
import com.jobai.backend.global.ai.dto.RerankResponse.RerankScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 요청한 페이지에 필요한 그룹만 재정렬해도 결과가 그대로인지 확인한다.
 *
 * <p>모든 그룹을 재정렬한 전체 목록(한 페이지에 100건)을 기준으로, 각 페이지가 그 목록을 자른 것과 같은지 본다.
 * 캐시에는 {@code searchWithoutMatchScores} 의 반환값이 그대로 저장되므로 이 메서드의 결과를 비교한다.
 * STRICT 그룹은 1~25번, RELAXED_EXACT 그룹은 26~55번이다.
 */
class JobSearchServiceGroupRerankTest {

    private static final String QUERY = "kafka 쓰는 백엔드";
    private static final int ALL = 100;

    private KeywordMatcher keywordMatcher;
    private JobSearchRepository jobSearchRepository;
    private VectorSearchRepository vectorSearchRepository;
    private AiRerankClient aiRerankClient;
    private JobSearchService service;

    @BeforeEach
    void setUp() {
        keywordMatcher = mock(KeywordMatcher.class);
        jobSearchRepository = mock(JobSearchRepository.class);
        vectorSearchRepository = mock(VectorSearchRepository.class);
        aiRerankClient = mock(AiRerankClient.class);
        EmbeddingService embeddingService = mock(EmbeddingService.class);
        QueryExpander queryExpander = mock(QueryExpander.class);

        SearchReranker reranker = new SearchReranker(aiRerankClient);
        ReflectionTestUtils.setField(reranker, "enabled", true);
        ReflectionTestUtils.setField(reranker, "topN", 50);

        service = new JobSearchService(
                keywordMatcher, jobSearchRepository, embeddingService, vectorSearchRepository,
                mock(ResumesRepository.class), mock(PrivateMatchScoreRepository.class),
                mock(PublicMatchScoreRepository.class), queryExpander, mock(HybridSearchMerger.class), reranker);
        ReflectionTestUtils.setField(service, "embeddingEnabled", true);
        ReflectionTestUtils.setField(service, "hybridEnabled", true);

        givenCategories(List.of("백엔드"));
        when(queryExpander.expand(anyString(), anyList())).thenReturn(new QueryExpansionResult(
                QUERY, List.of(), List.of(new RequirementGroup("KAFKA", List.of("kafka"))), List.of(), List.of()));
        when(embeddingService.embedQuery(anyString())).thenReturn(new float[]{0.1f});

        // 기술 조건이 있으면 STRICT 공고만, 없으면 전체를 돌려준다
        when(jobSearchRepository.searchPrivate(any(), anyInt(), anyInt())).thenAnswer(inv -> {
            SearchCondition condition = inv.getArgument(0);
            return jobs(1, condition.exactGroups().isEmpty() ? 55 : 25);
        });
        when(jobSearchRepository.searchPublic(any(), anyInt(), anyInt())).thenReturn(List.of());
        when(vectorSearchRepository.searchPrivateByVector(any(), anyDouble(), any(), anyInt(), anyInt()))
                .thenReturn(scored(jobs(1, 55)));
        when(vectorSearchRepository.searchPublicByVector(any(), anyDouble(), any(), anyInt(), anyInt()))
                .thenReturn(List.of());
        givenVectorRankDrops(0);

        // 벡터 순서(번호 오름차순)와 다른 순서가 나오도록 번호가 클수록 높은 점수를 준다
        when(aiRerankClient.rerank(any())).thenAnswer(inv -> Mono.just(new RerankResponse(
                inv.<RerankRequest>getArgument(0).candidates().stream()
                        .map(c -> new RerankScore(c.id(), c.source(), c.id())).toList())));
    }

    @ParameterizedTest(name = "{0}페이지")
    @ValueSource(ints = {0, 1, 2, 3})
    @DisplayName("Path B: 각 페이지의 공고·순서·건수가 전체를 재정렬한 결과와 같다")
    void pathB_페이지가_전체재정렬과_같다(int page) {
        assertPageMatchesFullRerank(page);
    }

    @ParameterizedTest(name = "{0}페이지")
    @ValueSource(ints = {0, 1, 2, 3})
    @DisplayName("Path D: 각 페이지의 공고·순서·건수가 전체를 재정렬한 결과와 같다")
    void pathD_페이지가_전체재정렬과_같다(int page) {
        givenCategories(List.of());
        assertPageMatchesFullRerank(page);
    }

    @Test
    @DisplayName("첫 그룹만으로 페이지가 차면 뒤 그룹은 재정렬하지 않는다")
    void 첫그룹으로_차면_한번만_재정렬() {
        JobSearchResponse response = service.searchWithoutMatchScores(QUERY, 0, 20);

        verify(aiRerankClient, times(1)).rerank(any());
        assertThat(response.jobs()).hasSize(20).allMatch(j -> "STRICT".equals(j.matchLevel()));
        assertThat(response.totalCount()).isEqualTo(55);
    }

    @Test
    @DisplayName("페이지가 첫 그룹의 마지막 공고에서 끝나면 한 번, 한 건이라도 모자라면 두 번 재정렬한다")
    void 그룹경계() {
        service.searchWithoutMatchScores(QUERY, 0, 25);
        verify(aiRerankClient, times(1)).rerank(any());

        clearInvocations(aiRerankClient);
        JobSearchResponse response = service.searchWithoutMatchScores(QUERY, 0, 26);
        verify(aiRerankClient, times(2)).rerank(any());
        assertThat(response.jobs()).hasSize(26);
        assertThat(response.jobs().get(25).matchLevel()).isEqualTo("RELAXED_EXACT");
    }

    @Test
    @DisplayName("임베딩이 없어 빠진 공고만큼 모자라면 다음 그룹까지 재정렬해 페이지를 채운다")
    void 벡터순위에서_빠진공고가_있으면_다음그룹까지() {
        givenVectorRankDrops(10); // STRICT 25건 중 15건만 남는다

        JobSearchResponse response = service.searchWithoutMatchScores(QUERY, 0, 20);

        verify(aiRerankClient, times(2)).rerank(any());
        assertThat(response.jobs()).hasSize(20);
        assertPageMatchesFullRerank(0);
    }

    @ParameterizedTest(name = "{0}페이지")
    @ValueSource(ints = {0, 1, 2})
    @DisplayName("재정렬 서버가 실패하면 그룹 순서와 그룹 안의 벡터 순서를 유지한다")
    void 재정렬실패시_벡터순서(int page) {
        doReturn(Mono.error(new IllegalStateException("ai-server down"))).when(aiRerankClient).rerank(any());

        JobSearchResponse response = service.searchWithoutMatchScores(QUERY, page, 20);

        assertThat(response.jobs()).extracting(JobSummary::id)
                .containsExactlyElementsOf(LongStream.rangeClosed(page * 20L + 1, Math.min(55, page * 20L + 20)).boxed().toList());
        assertThat(response.totalCount()).isEqualTo(55);
    }

    private void assertPageMatchesFullRerank(int page) {
        JobSearchResponse full = service.searchWithoutMatchScores(QUERY, 0, ALL);
        JobSearchResponse response = service.searchWithoutMatchScores(QUERY, page, 20);

        assertThat(response).isEqualTo(new JobSearchResponse(full.totalCount(),
                full.jobs().stream().skip(page * 20L).limit(20).toList(), full.searchInfo()));
    }

    private void givenCategories(List<String> categories) {
        when(keywordMatcher.extract(anyString())).thenReturn(new MatchResult(
                categories, null, null, null, List.of(), List.of(), null, List.of("kafka")));
    }

    /** 벡터 순위 조회에서 각 그룹의 앞 dropped 건이 빠지게 한다(임베딩이 없는 공고). */
    private void givenVectorRankDrops(int dropped) {
        when(vectorSearchRepository.rankPrivateByVector(any(), anyList())).thenAnswer(inv ->
                scored(inv.<List<Long>>getArgument(1).stream().skip(dropped).map(this::job).toList()));
    }

    private List<JobSummary> jobs(long from, long to) {
        return LongStream.rangeClosed(from, to).mapToObj(this::job).toList();
    }

    private List<ScoredJob> scored(List<JobSummary> jobs) {
        return jobs.stream().map(j -> new ScoredJob(j, j.id() / 1000.0)).toList();
    }

    /** 벡터 순서는 번호순이다. */
    private JobSummary job(long id) {
        return JobSummary.of(id, "PRIVATE", "공고 " + id, "회사", "서울", "백엔드", "정규직", "무관",
                "https://example.com/" + id, null, LocalDateTime.of(2026, 9, 1, 0, 0), "EXACT");
    }
}
