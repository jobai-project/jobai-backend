package com.jobai.backend.domain.matching.service;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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

    @RepeatedTest(20)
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

    @Test
    @DisplayName("같은 실행을 다시 발행하면 이전 발행분이 섞여 와도 남은 대상이 끝날 때 한 번만 완료된다")
    void 재발행_이전메시지섞임() {
        startRun(10);
        for (int i = 0; i < 4; i++) tracker.record(runId, "1:" + i, true);

        // 0~4는 점수가 있어 대상에서 빠졌다. 4는 점수만 저장하고 기록 전에 죽어 다시 전달될 메시지다
        tracker.startRun(runId, List.of("1:5", "1:6", "1:7", "1:8", "1:9"));
        tracker.record(runId, "1:4", true);
        for (int i = 5; i < 9; i++) {
            tracker.record(runId, "1:" + i, true); // 이전 발행분
            tracker.record(runId, "1:" + i, true); // 이번 발행분
        }
        verify(notifications, never()).sendNotificationsForExistingScores();

        tracker.record(runId, "1:9", true);
        tracker.record(runId, "1:9", true);

        verify(notifications, times(1)).sendNotificationsForExistingScores();
        assertThat(value("completed")).isEqualTo("5");
        assertThat(value("total")).isEqualTo("5");
    }

    @Test
    @DisplayName("다시 발행하는 순간 지워진 기록은 이번에 발행한 메시지가 다시 남긴다")
    void 재발행_지워진기록복구() {
        startRun(3);
        // 재발행 대상을 고른 직후, 기록을 지우기 직전에 이전 발행분 처리가 끝난 경우
        tracker.record(runId, "1:0", true);
        startRun(3);
        assertThat(value("completed")).isNull();

        for (int i = 0; i < 3; i++) tracker.record(runId, "1:" + i, true);

        verify(notifications, times(1)).sendNotificationsForExistingScores();
    }

    @Test
    @DisplayName("재발행 중에 이전 발행분이 동시에 처리돼도 완료가 빠지거나 겹치지 않는다")
    void 재발행_동시처리() {
        for (int round = 0; round < 20; round++) {
            String run = runId + "-" + round;
            List<String> ids = IntStream.range(0, 50).mapToObj(i -> "1:" + i).toList();
            tracker.startRun(run, ids);
            CompletableFuture<Void> old = CompletableFuture.runAsync(
                    () -> ids.subList(0, 49).parallelStream().forEach(id -> tracker.record(run, id, true)));
            tracker.startRun(run, ids);
            ids.parallelStream().forEach(id -> tracker.record(run, id, true));
            old.join();

            verify(notifications, times(round + 1)).sendNotificationsForExistingScores();
            assertThat(redis.opsForValue().get("jobai:scoring:" + run + ":completed")).isEqualTo("50");
        }
    }

    @Test
    @DisplayName("알림까지 보낸 실행을 다시 발행해도 알림을 또 보내지 않는다")
    void 완료된실행_재발행_알림중복없음() {
        startRun(2);
        tracker.record(runId, "1:0", true);
        tracker.record(runId, "1:1", false);

        tracker.startRun(runId, List.of("1:1"));
        tracker.record(runId, "1:1", true);

        verify(notifications, times(1)).sendNotificationsForExistingScores();
    }

    @Test
    @DisplayName("알림 담당이 죽은 뒤 다시 발행하면 새 대상의 마지막 이벤트가 알림을 맡는다")
    void 담당종료후_재발행_알림복구() {
        startRun(2);
        tracker.record(runId, "1:1", false);
        doThrow(new AppKilled()).when(notifications).sendNotificationsForExistingScores();
        assertThatThrownBy(() -> tracker.record(runId, "1:0", true)).isInstanceOf(AppKilled.class);
        reset(notifications);

        tracker.startRun(runId, List.of("1:1"));
        tracker.record(runId, "1:0", true);
        tracker.record(runId, "1:1", true);

        verify(notifications, times(1)).sendNotificationsForExistingScores();
    }

    private void startRun(int total) {
        tracker.startRun(runId, IntStream.range(0, total).mapToObj(i -> "1:" + i).toList());
    }

    private String value(String name) {
        return redis.opsForValue().get("jobai:scoring:" + runId + ":" + name);
    }

    /** catch (Exception)에 잡히지 않아 프로세스 종료처럼 그 자리에서 끊긴다. */
    private static class AppKilled extends Error {
    }
}
