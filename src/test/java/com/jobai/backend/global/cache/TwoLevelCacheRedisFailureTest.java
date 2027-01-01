package com.jobai.backend.global.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.springframework.cache.Cache;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/** 진짜 Redis 를 멈춰(응답 없음) 조회·저장·삭제가 모두 짧은 시간 안에 조용히 실패하는지 본다. */
@Testcontainers(disabledWithoutDocker = true)
class TwoLevelCacheRedisFailureTest {

    /** 제한 시간 한 번에 여유를 더한 값. 기본값 60초로 돌아가면 넘는다. */
    private static final Duration ONE_CALL = CacheConfig.REDIS_TIMEOUT.plusSeconds(2);

    @Container
    private final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private LettuceConnectionFactory connection;
    private Cache search;   // Redis 만 쓰는 캐시
    private Cache latest;   // 앱 메모리(L1)도 쓰는 캐시

    @BeforeEach
    void connect() {
        connection = new CacheConfig().cacheRedisConnectionFactory(redis.getHost(), redis.getMappedPort(6379), "");
        connection.afterPropertiesSet();
        connection.start();
        TwoLevelCacheManager manager = new TwoLevelCacheManager(connection, registry);
        search = manager.getCache(CacheNames.JOB_SEARCH);
        latest = manager.getCache(CacheNames.LATEST_JOBS);
        search.put("k", "v");
        latest.put("k", "v");
        assertThat(search.get("k", String.class)).isEqualTo("v");
    }

    @AfterEach
    void disconnect() {
        connection.destroy();
    }

    @Test
    @DisplayName("Redis 가 응답하지 않으면 조회는 미스가 되고, 저장·삭제·전체 삭제는 예외 없이 끝난다")
    void hangingRedisIsTreatedAsMiss() {
        DockerClientFactory.instance().client().pauseContainerCmd(redis.getContainerId()).exec();
        try {
            assertThat(assertTimeout(ONE_CALL, (ThrowingSupplier<Object>) () -> search.get("k"))).isNull();
            assertTimeout(ONE_CALL, () -> search.put("k", "new"));
            assertTimeout(ONE_CALL, () -> search.evict("k"));
            assertTimeout(ONE_CALL, () -> search.clear());
            assertThat(search.get("k", () -> "원본")).isEqualTo("원본");
            assertThat(registry.get("cache.l2.requests").tags("cache", CacheNames.JOB_SEARCH, "result", "miss").counter().count()).isEqualTo(2);

            // L1 이 있는 캐시는 Redis 없이도 답하고, 삭제는 L1 에 반영된다
            assertThat(latest.get("k", String.class)).isEqualTo("v");
            latest.evict("k");
            assertThat(latest.get("k")).isNull();
            latest.put("k", "v2");
            assertThat(latest.get("k", String.class)).isEqualTo("v2");
            latest.clear();
            assertThat(latest.get("k")).isNull();
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }

    @Test
    @DisplayName("Redis 가 내려가도 예외가 나가지 않는다")
    void stoppedRedisDoesNotThrow() {
        redis.stop();
        assertThatCode(() -> {
            assertThat(search.get("k")).isNull();
            search.put("k", "v");
            search.evict("k");
            search.clear();
        }).doesNotThrowAnyException();
    }
}
