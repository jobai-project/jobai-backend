package com.jobai.backend.global.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** 앱이 뜬 뒤 첫 캐시 연결 전에 진짜 Redis 를 멈춰, 줄 서는 시간이 제한되고 돌아오면 다시 연결되는지 본다. */
@Testcontainers(disabledWithoutDocker = true)
class CacheRedisFirstConnectionTest {

    private static final int REQUESTS = 50;

    /** 줄을 서면 50 × 500ms = 25초를 넘고, 제한하면 보통 1초 안팎이다. 느린 CI 를 생각해 그 사이에서 넉넉히 잡는다. */
    private static final Duration LIMIT = Duration.ofSeconds(12);

    @Container
    private final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private LettuceConnectionFactory connection;
    private Cache cache;
    private boolean paused;

    @BeforeEach
    void startWithoutConnecting() {
        connection = connect(redis.getHost(), redis.getMappedPort(6379));
        cache = cache(connection);
        DockerClientFactory.instance().client().pauseContainerCmd(redis.getContainerId()).exec();
        paused = true;
    }

    @AfterEach
    void tearDown() {
        if (paused) {
            resume();
        }
        pool.shutdownNow();
        connection.destroy();
    }

    @Test
    @DisplayName("첫 연결 전에 Redis 가 멈춰도 동시 50개가 줄 서서 오래 기다리지 않고, 돌아오면 다시 연결된다")
    void 동시요청_대기시간제한_복구() throws Exception {
        CyclicBarrier start = new CyclicBarrier(REQUESTS);
        List<Future<Duration>> waits = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            String key = "k" + i;
            waits.add(pool.submit(() -> {
                start.await();
                long from = System.nanoTime();
                assertThat(cache.get(key)).isNull();
                return Duration.ofNanos(System.nanoTime() - from);
            }));
        }
        for (Future<Duration> wait : waits) {
            assertThat(wait.get(60, TimeUnit.SECONDS)).isLessThan(LIMIT);
        }

        resume();
        assertReconnects();
    }

    @Test
    @DisplayName("첫 연결을 시도하거나 기다리던 요청이 중단돼도 잠금이 풀려 다시 연결된다")
    void 중단돼도_잠금해제_복구() throws Exception {
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) { // 하나는 연결을 시도하고 하나는 차례를 기다린다
            Thread thread = new Thread(() -> cache.get("k"));
            thread.start();
            threads.add(thread);
        }
        Thread.sleep(100);
        for (Thread thread : threads) {
            thread.interrupt();
        }
        for (Thread thread : threads) {
            thread.join(LIMIT.toMillis());
            assertThat(thread.isAlive()).isFalse();
        }

        resume();
        assertReconnects();
    }

    @Test
    @DisplayName("Redis 가 꺼져 있어도 연결 설정은 뜨고 조회는 미스가 된다")
    void 꺼진Redis_시작가능() {
        resume();
        int port = redis.getMappedPort(6379);
        redis.stop();
        assertThatCode(() -> {
            LettuceConnectionFactory off = connect("localhost", port);
            try {
                assertThat(cache(off).get("k")).isNull();
            } finally {
                off.destroy();
            }
        }).doesNotThrowAnyException();
    }

    private static LettuceConnectionFactory connect(String host, int port) {
        LettuceConnectionFactory factory = new CacheConfig().cacheRedisConnectionFactory(host, port, "");
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }

    private static Cache cache(LettuceConnectionFactory factory) {
        return new TwoLevelCacheManager(factory, new SimpleMeterRegistry()).getCache(CacheNames.JOB_SEARCH);
    }

    /** 항상 새 스레드에서 확인한다. 잠금을 쥔 스레드를 다시 쓰면 풀리지 않은 잠금을 놓친다. */
    private void assertReconnects() throws Exception {
        FutureTask<Boolean> reconnect = new FutureTask<>(() -> {
            long deadline = System.nanoTime() + LIMIT.toNanos();
            while (System.nanoTime() < deadline) {
                cache.put("back", "v");
                if ("v".equals(cache.get("back", String.class))) {
                    return true;
                }
                Thread.sleep(100);
            }
            return false;
        });
        new Thread(reconnect).start();
        assertThat(reconnect.get(60, TimeUnit.SECONDS)).isTrue();
    }

    private void resume() {
        DockerClientFactory.instance().client().unpauseContainerCmd(redis.getContainerId()).exec();
        paused = false;
    }
}
