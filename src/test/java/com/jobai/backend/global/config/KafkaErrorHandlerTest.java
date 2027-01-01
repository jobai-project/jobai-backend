package com.jobai.backend.global.config;

import com.jobai.backend.domain.matching.service.ScoringCompletionTracker;
import com.jobai.backend.global.ai.exception.AiClientException;
import com.jobai.backend.global.ai.exception.AiServerUnavailableException;
import com.jobai.backend.global.kafka.event.ScoringRequestEvent;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.kafka.test.utils.KafkaTestUtils;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 운영 에러 핸들러를 실제 브로커에 붙여 재시도 횟수, DLT, 그룹 이탈 여부를 확인한다. */
@EmbeddedKafka(partitions = 1, topics = {"outage", "outage.DLT", "bad", "bad.DLT"})
class KafkaErrorHandlerTest {

    private final ScoringCompletionTracker tracker = mock(ScoringCompletionTracker.class);
    private KafkaMessageListenerContainer<String, Object> container;
    private DefaultKafkaProducerFactory<String, Object> producerFactory;

    @AfterEach
    void tearDown() {
        if (container != null) container.stop();
        if (producerFactory != null) producerFactory.destroy();
    }

    @Test
    @DisplayName("AI 일시 장애는 3회를 넘겨 재시도하고, 그동안 그룹에서 빠지지 않는다")
    void AI장애_길게재시도(EmbeddedKafkaBroker broker) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(1);
        // 재시도 대기 합계(1+2+4+8+10=25초)가 max.poll.interval.ms(13초)보다 길다
        start(broker, "outage", 13_000, lost, () -> {
            if (attempts.incrementAndGet() <= 5) {
                throw AiServerUnavailableException.wrapIfUnavailable(
                        new AiClientException(HttpStatus.SERVICE_UNAVAILABLE, ""));
            }
            done.countDown();
        });

        assertThat(done.await(50, TimeUnit.SECONDS)).isTrue();
        assertThat(attempts).hasValue(6);
        assertThat(lost).hasValue(0);
        assertThat(dltCount(broker, "outage.DLT", Duration.ofSeconds(2))).isZero();
        verifyNoInteractions(tracker);
    }

    @Test
    @DisplayName("잘못된 요청(4xx)은 지금처럼 3회 재시도 후 DLT로 간다")
    void 잘못된요청_빨리포기(EmbeddedKafkaBroker broker) {
        AtomicInteger attempts = new AtomicInteger();
        long start = System.nanoTime();
        start(broker, "bad", 300_000, new AtomicInteger(), () -> {
            attempts.incrementAndGet();
            throw AiServerUnavailableException.wrapIfUnavailable(new AiClientException(HttpStatus.UNPROCESSABLE_ENTITY, ""));
        });

        assertThat(dltCount(broker, "bad.DLT", Duration.ofSeconds(20))).isEqualTo(1);
        assertThat(attempts).hasValue(4);
        // 실패는 DLT로 보낸 뒤 한 번만 센다
        verify(tracker, timeout(5_000).times(1)).record(any(ScoringRequestEvent.class), eq(false));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }

    private void start(EmbeddedKafkaBroker broker, String topic, int maxPollInterval, AtomicInteger lost, Runnable body) {
        producerFactory = new DefaultKafkaProducerFactory<>(
                KafkaTestUtils.producerProps(broker));
        producerFactory.setKeySerializer(new StringSerializer());
        producerFactory.setValueSerializer(new JsonSerializer<>());
        KafkaTemplate<String, Object> template = new KafkaTemplate<>(producerFactory);

        Map<String, Object> props = KafkaTestUtils.consumerProps(topic + "-group", "false", broker);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, maxPollInterval);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, JsonDeserializer.class);
        props.put(JsonDeserializer.TRUSTED_PACKAGES, "com.jobai.backend.*");

        ContainerProperties cp = new ContainerProperties(topic);
        cp.setAckMode(ContainerProperties.AckMode.RECORD);
        cp.setMessageListener((MessageListener<String, Object>) record -> body.run());
        cp.setConsumerRebalanceListener(new ConsumerAwareRebalanceListener() {
            @Override
            public void onPartitionsLost(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
                lost.incrementAndGet();
            }
        });
        container = new KafkaMessageListenerContainer<>(new DefaultKafkaConsumerFactory<>(props), cp);
        container.setCommonErrorHandler(new KafkaConfig().kafkaErrorHandler(template, tracker));
        container.start();
        ContainerTestUtils.waitForAssignment(container, 1);
        template.send(topic, "k", new ScoringRequestEvent("run", 1L, 1L, "a@example.invalid", 2L, "PRIVATE", "jd",
                List.of(), List.of(), List.of(), 1, 70, null, null, null, null, null, null));
    }

    private int dltCount(EmbeddedKafkaBroker broker, String topic, Duration timeout) {
        Map<String, Object> props = KafkaTestUtils.consumerProps(topic + "-check", "true", broker);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                props, new StringDeserializer(), new StringDeserializer()).createConsumer()) {
            consumer.subscribe(List.of(topic));
            long end = System.nanoTime() + timeout.toNanos();
            int count = 0;
            while (count == 0 && System.nanoTime() < end) count += consumer.poll(Duration.ofMillis(300)).count();
            return count;
        }
    }
}
