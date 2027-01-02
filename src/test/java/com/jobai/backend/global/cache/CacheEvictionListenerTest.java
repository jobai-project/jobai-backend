package com.jobai.backend.global.cache;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/** 진짜 Redis 를 멈췄다 풀면서 전체 삭제의 성공, 재시도 후 성공, 최종 실패를 본다. */
@Testcontainers(disabledWithoutDocker = true)
class CacheEvictionListenerTest {

    private static final String DONE = "전체 캐시 무효화 완료";
    private static final String GAVE_UP = "[CacheEviction] 캐시 무효화 실패";
    private static final String ONE_FAILED = "L2 전체 무효화 실패";

    @Container
    private final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private final Logger logger = (Logger) LoggerFactory.getLogger("com.jobai.backend.global.cache");
    private final List<ILoggingEvent> logs = new CopyOnWriteArrayList<>();
    private final CountDownLatch firstFailure = new CountDownLatch(1);
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            logs.add(event);
            if (event.getFormattedMessage().contains(ONE_FAILED)) {
                firstFailure.countDown();
            }
        }
    };

    private LettuceConnectionFactory connection;
    private TwoLevelCacheManager manager;
    private CacheEvictionListener listener;
    private boolean paused;

    @BeforeEach
    void setUp() {
        connection = new CacheConfig().cacheRedisConnectionFactory(redis.getHost(), redis.getMappedPort(6379), "");
        connection.afterPropertiesSet();
        connection.start();
        manager = new TwoLevelCacheManager(connection, new SimpleMeterRegistry());
        listener = new CacheEvictionListener(manager);
        manager.getCacheNames().forEach(name -> cache(name).put("k", "이전 값"));
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        if (paused) {
            resume();
        }
        connection.destroy();
    }

    @Test
    @DisplayName("성공하면 한 번에 모두 비우고 완료로 남긴다")
    void 삭제성공() {
        evict();

        assertThat(manager.getCacheNames()).allSatisfy(name -> assertThat(cache(name).get("k")).isNull());
        assertThat(messages()).anyMatch(m -> m.contains(DONE) && m.contains("1번째 시도"));
        assertThat(warnings()).isEmpty();
    }

    @Test
    @DisplayName("처음에 실패해도 Redis 가 돌아오면 재시도로 모두 비우고 완료로 남긴다")
    void 재시도후성공() throws Exception {
        pause();
        CompletableFuture<Void> eviction = CompletableFuture.runAsync(this::evict);
        assertThat(firstFailure.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(messages()).noneMatch(m -> m.contains(DONE));
        resume();
        eviction.get(20, TimeUnit.SECONDS);

        assertThat(manager.getCacheNames()).allSatisfy(name -> assertThat(cache(name).get("k")).isNull());
        assertThat(messages()).anyMatch(m -> m.contains(DONE)).noneMatch(m -> m.contains(DONE) && m.contains("1번째 시도"));
        assertThat(messages()).noneMatch(m -> m.contains(GAVE_UP));
    }

    @Test
    @DisplayName("끝까지 실패하면 정해진 횟수에서 멈추고 경고를 남기며, 그동안 조회는 막히지 않는다")
    void 끝까지실패() throws Exception {
        pause();
        int caches = manager.getCacheNames().size();
        Duration limit = CacheConfig.REDIS_TIMEOUT.multipliedBy((long) caches * CacheEvictionListener.MAX_ATTEMPTS)
                .plus(CacheEvictionListener.RETRY_INTERVAL.multipliedBy(CacheEvictionListener.MAX_ATTEMPTS - 1L))
                .plusSeconds(5);
        CompletableFuture<Void> eviction = CompletableFuture.runAsync(() -> assertTimeout(limit, this::evict));

        assertThat(firstFailure.await(10, TimeUnit.SECONDS)).isTrue();
        assertTimeout(CacheConfig.REDIS_TIMEOUT.plusSeconds(2), () -> cache(CacheNames.JOB_SEARCH).get("k"));
        assertThat(eviction).isNotDone();
        eviction.get(limit.toSeconds() + 5, TimeUnit.SECONDS);

        assertThat(messages()).noneMatch(m -> m.contains(DONE));
        assertThat(messages()).filteredOn(m -> m.contains(ONE_FAILED)).hasSize(caches * CacheEvictionListener.MAX_ATTEMPTS);
        assertThat(warnings()).filteredOn(m -> m.contains(GAVE_UP)).singleElement().asString()
                .contains(manager.getCacheNames()).contains("최대 24시간");

        // 남는 한계: Redis 가 돌아오면 지우지 못한 이전 값이 다시 보인다
        resume();
        assertThat(cache(CacheNames.JOB_SEARCH).get("k", String.class)).isEqualTo("이전 값");
    }

    private void evict() {
        listener.onPipelineComplete(new PipelineCacheEvictionEvent(this));
    }

    private Cache cache(String name) {
        return manager.getCache(name);
    }

    private List<String> messages() {
        return logs.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<String> warnings() {
        return logs.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN))
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private void pause() {
        DockerClientFactory.instance().client().pauseContainerCmd(redis.getContainerId()).exec();
        paused = true;
    }

    private void resume() {
        DockerClientFactory.instance().client().unpauseContainerCmd(redis.getContainerId()).exec();
        paused = false;
    }
}
