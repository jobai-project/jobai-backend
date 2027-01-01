package com.jobai.backend.global.kafka.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobai.backend.domain.matching.entity.PrivateMatchScore;
import com.jobai.backend.domain.matching.repository.PrivateMatchScoreRepository;
import com.jobai.backend.domain.matching.service.ScoringCompletionTracker;
import com.jobai.backend.domain.member.entity.Member;
import com.jobai.backend.domain.member.entity.Resumes;
import com.jobai.backend.domain.member.repository.MemberRepository;
import com.jobai.backend.domain.member.repository.ResumesRepository;
import com.jobai.backend.domain.privatejobposting.entity.PrivateJobPosting;
import com.jobai.backend.domain.privatejobposting.repository.PrivateJobPostingRepository;
import com.jobai.backend.global.ai.client.AiScoringClient;
import com.jobai.backend.global.ai.dto.ScorePrivateResponse;
import com.jobai.backend.global.ai.exception.AiClientException;
import com.jobai.backend.global.ai.exception.AiServerUnavailableException;
import com.jobai.backend.global.kafka.event.ScoringRequestEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KafkaScoringConsumerTest {

    private AiScoringClient aiScoringClient;
    private PrivateMatchScoreRepository privateMatchScoreRepository;
    private PrivateJobPostingRepository privateJobPostingRepository;
    private ResumesRepository resumesRepository;
    private MemberRepository memberRepository;
    private ObjectMapper objectMapper;
    private ScoringCompletionTracker completionTracker;

    private KafkaScoringConsumer consumer;

    @BeforeEach
    void setUp() {
        aiScoringClient = Mockito.mock(AiScoringClient.class);
        privateMatchScoreRepository = Mockito.mock(PrivateMatchScoreRepository.class);
        privateJobPostingRepository = Mockito.mock(PrivateJobPostingRepository.class);
        resumesRepository = Mockito.mock(ResumesRepository.class);
        memberRepository = Mockito.mock(MemberRepository.class);
        objectMapper = new ObjectMapper();
        completionTracker = Mockito.mock(ScoringCompletionTracker.class);

        consumer = new KafkaScoringConsumer(
                aiScoringClient,
                privateMatchScoreRepository,
                privateJobPostingRepository,
                resumesRepository,
                memberRepository,
                objectMapper,
                completionTracker
        );
    }

    @Test
    @DisplayName("이미 점수가 존재하면 AI 호출 없이 스킵한다 (멱등성)")
    void consume_이미점수존재_스킵() {
        ScoringRequestEvent event = createEvent(70);
        when(privateMatchScoreRepository.existsByResumeIdAndPrivateJobPostingId(1L, 100L))
                .thenReturn(true);

        consumer.consume(event);

        verify(aiScoringClient, never()).scorePrivate(any());
        verify(privateMatchScoreRepository, never()).save(any());
        verify(completionTracker).record(event, true);
    }

    @Test
    @DisplayName("정상 처리 시 AI 호출 → DB 저장 → 완료 기록")
    void consume_정상처리_AI호출_DB저장_완료기록() {
        ScoringRequestEvent event = createEvent(70);
        when(privateMatchScoreRepository.existsByResumeIdAndPrivateJobPostingId(1L, 100L))
                .thenReturn(false);

        ScorePrivateResponse response = new ScorePrivateResponse(
                65.0, false, List.of("Java"), List.of("Kotlin"), true, "Good fit", "v1"
        );
        when(aiScoringClient.scorePrivate(any())).thenReturn(Mono.just(response));
        when(privateJobPostingRepository.getReferenceById(100L))
                .thenReturn(Mockito.mock(PrivateJobPosting.class));
        when(resumesRepository.getReferenceById(1L))
                .thenReturn(Mockito.mock(Resumes.class));
        when(memberRepository.getReferenceById(1L))
                .thenReturn(Mockito.mock(Member.class));

        consumer.consume(event);

        // AI 호출 검증
        verify(aiScoringClient).scorePrivate(any());
        // DB 저장 검증
        verify(privateMatchScoreRepository).save(any(PrivateMatchScore.class));
        // 저장한 뒤에 성공으로 기록한다
        InOrder inOrder = inOrder(privateMatchScoreRepository, completionTracker);
        inOrder.verify(privateMatchScoreRepository).save(any(PrivateMatchScore.class));
        inOrder.verify(completionTracker).record(event, true);
    }

    @Test
    @DisplayName("AI 응답이 null이면 예외가 발생한다")
    void consume_AI응답null_예외발생() {
        ScoringRequestEvent event = createEvent(70);
        when(privateMatchScoreRepository.existsByResumeIdAndPrivateJobPostingId(1L, 100L))
                .thenReturn(false);
        when(aiScoringClient.scorePrivate(any())).thenReturn(Mono.empty());

        assertThatThrownBy(() -> consumer.consume(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AI 점수 응답 null");
    }

    @Test
    @DisplayName("재시도할 수 있는 실패는 완료로 세지 않는다")
    void consume_실패_완료로세지않음() {
        ScoringRequestEvent event = createEvent(70);
        when(aiScoringClient.scorePrivate(any()))
                .thenReturn(Mono.error(new AiClientException(HttpStatus.SERVICE_UNAVAILABLE, "")));

        assertThatThrownBy(() -> consumer.consume(event)).isInstanceOf(AiServerUnavailableException.class);

        verifyNoInteractions(completionTracker);
    }

    // --- 헬퍼 메서드 ---

    private ScoringRequestEvent createEvent(int scoreThreshold) {
        return new ScoringRequestEvent(
                "test-pipeline-run-id",
                1L,       // resumeId
                1L,       // memberId
                "test@test.com",
                100L,     // postingId
                "PRIVATE",
                "백엔드 개발자\nJava/Spring 경력자 모집",
                List.of(0.4, 0.5, 0.6),  // jdVector
                List.of(0.1, 0.2, 0.3),  // resumeVector
                List.of("Java", "Spring"),
                3,        // experienceYears
                scoreThreshold,
                "백엔드 개발자",
                "테스트회사",
                "서울",
                "정규직",
                "백엔드",
                null      // deadline
        );
    }
}
