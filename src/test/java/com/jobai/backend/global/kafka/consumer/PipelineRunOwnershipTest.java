package com.jobai.backend.global.kafka.consumer;

import com.jobai.backend.domain.matching.service.PublicMatchBatchService;
import com.jobai.backend.domain.matching.service.ScoringDispatcher;
import com.jobai.backend.domain.privatejobposting.service.PrivateJobPostingService;
import com.jobai.backend.domain.search.service.EmbeddingBatchService;
import com.jobai.backend.global.kafka.event.PipelineStageCompleteEvent;
import com.jobai.backend.global.kafka.producer.KafkaPipelineProducer;
import com.jobai.backend.global.kafka.producer.KafkaPipelineProducer.RunOwner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 발행이 실패로 보인 이벤트가 늦게 도착해도 순차 경로와 Orchestrator 중 한쪽만 처리하는지 확인한다. */
@Testcontainers
class PipelineRunOwnershipTest {

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;

    private final PrivateJobPostingService postingService = mock(PrivateJobPostingService.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
    private final KafkaPipelineProducer producer =
            new KafkaPipelineProducer(kafkaTemplate, new StringRedisTemplate(connectionFactory));
    private final KafkaPipelineOrchestrator orchestrator = new KafkaPipelineOrchestrator(
            postingService, mock(EmbeddingBatchService.class), mock(ScoringDispatcher.class),
            mock(PublicMatchBatchService.class), producer, mock(ApplicationEventPublisher.class));
    private final String runId = UUID.randomUUID().toString();

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @Test
    @DisplayName("순차 경로가 맡은 뒤 늦게 도착한 이벤트는 무시한다")
    void 늦게도착한이벤트_무시() {
        assertThat(producer.claimRun(runId, RunOwner.SEQUENTIAL)).isTrue();

        orchestrator.onCollectionComplete(event());

        verifyNoInteractions(postingService, kafkaTemplate);
    }

    @Test
    @DisplayName("이벤트 처리가 시작됐으면 순차 경로는 맡지 못하고, 같은 이벤트의 재전달은 계속 처리한다")
    void 이벤트먼저처리_순차경로거절() {
        when(kafkaTemplate.send(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        orchestrator.onCollectionComplete(event());
        assertThat(producer.claimRun(runId, RunOwner.SEQUENTIAL)).isFalse();
        orchestrator.onCollectionComplete(event());

        verify(postingService, times(2)).classifyUnclassified(100);
    }

    private PipelineStageCompleteEvent event() {
        return new PipelineStageCompleteEvent(runId, PipelineStageCompleteEvent.COLLECTION, 0, "", Instant.now());
    }
}
