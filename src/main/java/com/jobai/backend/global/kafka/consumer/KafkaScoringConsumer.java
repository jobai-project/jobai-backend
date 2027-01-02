package com.jobai.backend.global.kafka.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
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
import com.jobai.backend.global.ai.dto.ScorePrivateRequest;
import com.jobai.backend.global.ai.dto.ScorePrivateResponse;
import com.jobai.backend.global.ai.exception.AiServerUnavailableException;
import com.jobai.backend.global.kafka.event.ScoringRequestEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@Profile("kafka")
@RequiredArgsConstructor
public class KafkaScoringConsumer {

    private final AiScoringClient aiScoringClient;
    private final PrivateMatchScoreRepository privateMatchScoreRepository;
    private final PrivateJobPostingRepository privateJobPostingRepository;
    private final ResumesRepository resumesRepository;
    private final MemberRepository memberRepository;
    private final ObjectMapper objectMapper;
    private final ScoringCompletionTracker completionTracker;

    /**
     * 스코어링 요청 이벤트를 수신하여 AI 호출 → 점수 저장을 처리한다.
     * 멱등성 보장: 이미 점수가 존재하면 스킵한다.
     * 성공은 여기서, 실패는 재시도가 모두 끝난 뒤 에러 핸들러(KafkaConfig)에서 완료로 기록한다.
     * 알림은 전체 완료 시 BatchNotificationHelper로 배치 발송한다 (동기 경로와 동일한 계약).
     */
    @KafkaListener(
            topics = "jobai.scoring.request",
            groupId = "jobai-scoring-group",
            concurrency = "6",
            properties = {
                    "spring.json.value.default.type=com.jobai.backend.global.kafka.event.ScoringRequestEvent"
            }
    )
    public void consume(ScoringRequestEvent event) {
        log.info("[Kafka 스코어링] 수신: resumeId={}, postingId={}, source={}",
                event.resumeId(), event.postingId(), event.postingSource());

        // 멱등성: 이미 점수가 존재하면 스킵
        if ("PRIVATE".equals(event.postingSource())
                && privateMatchScoreRepository.existsByResumeIdAndPrivateJobPostingId(
                        event.resumeId(), event.postingId())) {
            log.info("[Kafka 스코어링] 이미 점수 존재, 스킵: resumeId={}, postingId={}",
                    event.resumeId(), event.postingId());
            completionTracker.record(event, true);
            return;
        }

        // AI 스코어링 호출
        ScorePrivateRequest request = new ScorePrivateRequest(
                event.jdText(),
                event.jdVector(),
                event.resumeVector(),
                event.resumeSkills(),
                event.experienceYears()
        );

        ScorePrivateResponse response = callAi(request);
        if (response == null) {
            throw new IllegalStateException(
                    "AI 점수 응답 null: resumeId=" + event.resumeId() + ", postingId=" + event.postingId());
        }

        int score = (int) Math.round(response.score());

        // DB 저장
        PrivateJobPosting posting = privateJobPostingRepository.getReferenceById(event.postingId());
        Resumes resume = resumesRepository.getReferenceById(event.resumeId());
        Member member = memberRepository.getReferenceById(event.memberId());

        privateMatchScoreRepository.save(PrivateMatchScore.builder()
                .member(member)
                .resume(resume)
                .privateJobPosting(posting)
                .score(score)
                .scoreReason(response.scoreReason())
                .matchedSkills(toJson(response.matchedSkills()))
                .missingSkills(toJson(response.missingSkills()))
                .careerMet(response.careerMet())
                .modelVersion(response.modelVersion())
                .build());

        log.info("[Kafka 스코어링] 저장 완료: resumeId={}, postingId={}, score={}",
                event.resumeId(), event.postingId(), score);

        completionTracker.record(event, true);
    }

    /** AI 일시 장애는 에러 핸들러가 길게 재시도하도록 전용 예외로 바꿔 던진다. */
    private ScorePrivateResponse callAi(ScorePrivateRequest request) {
        try {
            return aiScoringClient.scorePrivate(request).block();
        } catch (RuntimeException e) {
            throw AiServerUnavailableException.wrapIfUnavailable(e);
        }
    }

    private String toJson(List<String> list) {
        if (list == null) return "[]";
        try {
            return objectMapper.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }
}
