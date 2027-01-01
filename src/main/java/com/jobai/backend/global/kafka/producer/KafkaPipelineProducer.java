package com.jobai.backend.global.kafka.producer;

import com.jobai.backend.global.kafka.event.PipelineStageCompleteEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

@Slf4j
@Component
@Profile("kafka")
@RequiredArgsConstructor
public class KafkaPipelineProducer {

    private static final String TOPIC_PREFIX = "jobai.pipeline.";

    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final StringRedisTemplate stringRedisTemplate;

    /** 수집 이후 단계를 처리하는 쪽. */
    public enum RunOwner { ORCHESTRATOR, SEQUENTIAL }

    /**
     * 이 실행의 수집 이후 단계를 맡는다. 먼저 맡은 쪽만 true를 받고, 같은 쪽이 다시 호출하면 계속 true다.
     * 발행이 실패로 보였지만 이벤트가 나중에 도착해도 두 경로가 함께 처리하지 않게 한다.
     */
    public boolean claimRun(String pipelineRunId, RunOwner owner) {
        String key = "jobai:pipeline:" + pipelineRunId + ":owner";
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setIfAbsent(key, owner.name(), Duration.ofHours(24)))
                || owner.name().equals(stringRedisTemplate.opsForValue().get(key));
    }

    /**
     * 파이프라인 단계 완료 이벤트를 해당 단계의 토픽에 발행한다.
     * 반환된 Future로 발행 성공/실패를 호출자가 확인할 수 있다.
     */
    public CompletableFuture<Void> sendStageComplete(PipelineStageCompleteEvent event) {
        String topic = TOPIC_PREFIX + event.stage().toLowerCase() + "-complete";
        return kafkaTemplate.send(topic, event.pipelineRunId(), event)
                .thenAccept(result ->
                        log.info("[Kafka 파이프라인] {} 완료 이벤트 발행: pipelineRunId={}, 처리={}건",
                                event.stage(), event.pipelineRunId(), event.processedCount()))
                .whenComplete((ignored, ex) -> {
                    if (ex != null) {
                        log.error("[Kafka 파이프라인] {} 완료 이벤트 발행 실패: {}",
                                event.stage(), ex.getMessage());
                    }
                });
    }
}
