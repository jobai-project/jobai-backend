package com.jobai.backend.domain.matching.service;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 완료 판정은 Redis 스크립트에 의존하므로 실제 Redis로 확인한다. */
@Testcontainers
class ScoringCompletionTrackerTest {

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;

    private final BatchNotificationHelper notifications = mock(BatchNotificationHelper.class);
    private final String runId = UUID.randomUUID().toString();
    private ScoringCompletionTracker tracker;

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redis = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void setUp() {
        tracker = new ScoringCompletionTracker(redis, notifications);
    }

    @Test
    @DisplayName("여러 스레드가 같은 이벤트를 중복 기록해도 완료 판정과 알림은 한 번뿐이다")
    void 동시기록_알림한번() {
        startRun(300);

        IntStream.range(0, 900).parallel().forEach(i -> tracker.record(runId, "1:" + i % 300, true));

        verify(notifications, times(1)).sendNotificationsForExistingScores();
        assertThat(value("completed")).isEqualTo("300");
        assertThat(value("result")).contains("300건 처리, 실패 0건");
    }

    @Test
    @DisplayName("전부 끝나기 전에는 완료로 판정하지 않는다")
    void 미완료_알림없음() {
        startRun(2);

        tracker.record(runId, "1:0", true);
        tracker.record(runId, "1:0", true);

        verify(notifications, never()).sendNotificationsForExistingScores();
        assertThat(value("result")).isNull();
    }

    @Test
    @DisplayName("마지막으로 끝난 이벤트가 실패여도 완료로 판정한다")
    void 마지막실패_완료판정() {
        startRun(2);

        tracker.record(runId, "1:0", true);
        tracker.record(runId, "1:1", false);

        verify(notifications, times(1)).sendNotificationsForExistingScores();
        assertThat(value("result")).contains("2건 처리, 실패 1건");
    }

    @Test
    @DisplayName("완료 판정 직후 앱이 죽으면 같은 메시지가 다시 올 때 알림을 이어서 보낸다")
    void 완료판정직후종료_알림복구() {
        startRun(2);
        tracker.record(runId, "1:0", true);
        doThrow(new AppKilled()).when(notifications).sendNotificationsForExistingScores();
        assertThatThrownBy(() -> tracker.record(runId, "1:1", true)).isInstanceOf(AppKilled.class);
        assertThat(value("result")).isNull();
        reset(notifications);

        // 재시작 후: 이미 커밋된 다른 이벤트는 담당이 아니고, 커밋되지 않은 마지막 이벤트만 이어받는다
        ScoringCompletionTracker restarted = new ScoringCompletionTracker(redis, notifications);
        restarted.record(runId, "1:0", true);
        verify(notifications, never()).sendNotificationsForExistingScores();
        restarted.record(runId, "1:1", true);
        restarted.record(runId, "1:1", true);

        verify(notifications, times(1)).sendNotificationsForExistingScores();
        assertThat(value("completed")).isEqualTo("2");
    }

    private void startRun(int total) {
        redis.opsForValue().set("jobai:scoring:" + runId + ":total", String.valueOf(total));
    }

    private String value(String name) {
        return redis.opsForValue().get("jobai:scoring:" + runId + ":" + name);
    }

    /** catch (Exception)에 잡히지 않아 프로세스 종료처럼 그 자리에서 끊긴다. */
    private static class AppKilled extends Error {
    }
}
