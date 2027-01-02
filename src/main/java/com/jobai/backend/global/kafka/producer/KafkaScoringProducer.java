package com.jobai.backend.global.kafka.producer;

import com.jobai.backend.global.kafka.event.ScoringRequestEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;

@Slf4j
@Component
@Profile("kafka")
@RequiredArgsConstructor
public class KafkaScoringProducer {

    private static final String TOPIC = "jobai.scoring.request";

    private final KafkaTemplate<String, Object> kafkaTemplate;

    /**
     * 스코어링 요청 이벤트를 Kafka 토픽에 비동기 발행한다.
     * 발행 실패를 완료 판정에 반영하는 일은 호출자가 반환된 Future로 처리한다.
     */
    public CompletableFuture<?> send(ScoringRequestEvent event) {
        String key = event.resumeId() + ":" + event.postingId();
        return kafkaTemplate.send(TOPIC, key, event)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("[Kafka] 스코어링 요청 발행 실패: key={}, error={}", key, ex.getMessage());
                    }
                });
    }
}
