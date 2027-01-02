package com.jobai.backend.global.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheWriter;

import java.util.concurrent.Callable;

/**
 * L1(Caffeine) + L2(Redis) Look-through 캐시.
 *
 * <p>L2(Redis) 장애 시에도 서비스가 중단되지 않도록 모든 Redis 호출을
 * try-catch로 감싼다. get은 캐시 미스로 처리하고, put/evict/clear 실패는
 * 로그만 남긴다. 전체 삭제의 성공 여부가 필요하면 {@link #tryClear()}를 쓴다. L1이 활성화된 캐시는 Redis 장애 중에도 L1 히트가 가능하다.
 *
 * <pre>
 * get(key):
 *   1. L1 확인 → HIT → 반환
 *   2. L2 확인 → HIT → L1 적재 → 반환 (L2 장애 시 MISS로 처리)
 *   3. MISS → null 반환 (Spring이 원본 메서드 호출 후 put)
 *
 * put(key, value):
 *   1. L2 저장 (실패 시 무시)
 *   2. L1 저장 (L1 활성 시)
 *
 * evict(key):
 *   1. L1 제거
 *   2. L2 제거 (실패 시 무시)
 * </pre>
 */
@Slf4j
public class TwoLevelCache implements org.springframework.cache.Cache {

    private final String name;
    private final Cache<Object, Object> caffeineCache;
    private final RedisCache redisCache;
    private final Counter l2HitCounter;
    private final Counter l2MissCounter;

    public TwoLevelCache(String name,
                         CacheTtlConfig config,
                         RedisCacheWriter cacheWriter,
                         RedisCacheConfiguration redisConfig,
                         MeterRegistry meterRegistry) {
        this.name = name;

        if (config.hasL1()) {
            this.caffeineCache = Caffeine.newBuilder()
                    .maximumSize(config.l1MaxSize())
                    .expireAfterWrite(config.l1Ttl())
                    .recordStats()
                    .build();
            CaffeineCacheMetrics.monitor(meterRegistry, this.caffeineCache, name);
        } else {
            this.caffeineCache = null;
        }

        this.redisCache = new InternalRedisCache(name, cacheWriter, redisConfig);

        this.l2HitCounter = Counter.builder("cache.l2.requests")
                .tag("cache", name)
                .tag("result", "hit")
                .register(meterRegistry);
        this.l2MissCounter = Counter.builder("cache.l2.requests")
                .tag("cache", name)
                .tag("result", "miss")
                .register(meterRegistry);
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Object getNativeCache() {
        return this;
    }

    @Override
    public ValueWrapper get(Object key) {
        // L1 확인
        if (caffeineCache != null) {
            Object l1Value = caffeineCache.getIfPresent(key);
            if (l1Value != null) {
                return () -> l1Value;
            }
        }

        // L2 확인 — Redis 장애 시 캐시 미스로 처리
        try {
            ValueWrapper l2Result = redisCache.get(key);
            if (l2Result != null) {
                l2HitCounter.increment();
                if (caffeineCache != null && l2Result.get() != null) {
                    caffeineCache.put(key, l2Result.get());
                }
                return l2Result;
            }
        } catch (Exception e) {
            log.warn("[Cache] '{}' L2 조회 실패, 캐시 미스로 처리: {}", name, e.getMessage());
        }

        l2MissCounter.increment();
        return null;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T get(Object key, Class<T> type) {
        ValueWrapper wrapper = get(key);
        if (wrapper == null) {
            return null;
        }
        Object value = wrapper.get();
        if (value != null && type != null && !type.isInstance(value)) {
            throw new IllegalStateException(
                    "캐시 '" + name + "'에서 키 '" + key + "'의 값이 [" + type.getName() + "] 타입이 아닙니다: " + value.getClass().getName());
        }
        return (T) value;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T get(Object key, Callable<T> valueLoader) {
        ValueWrapper wrapper = get(key);
        if (wrapper != null) {
            return (T) wrapper.get();
        }

        try {
            T value = valueLoader.call();
            put(key, value);
            return value;
        } catch (Exception e) {
            throw new ValueRetrievalException(key, valueLoader, e);
        }
    }

    @Override
    public void put(Object key, Object value) {
        try {
            redisCache.put(key, value);
        } catch (Exception e) {
            log.warn("[Cache] '{}' L2 저장 실패: {}", name, e.getMessage());
        }
        if (caffeineCache != null && value != null) {
            caffeineCache.put(key, value);
        }
    }

    @Override
    public void evict(Object key) {
        if (caffeineCache != null) {
            caffeineCache.invalidate(key);
        }
        try {
            redisCache.evict(key);
        } catch (Exception e) {
            log.warn("[Cache] '{}' L2 제거 실패: key={}, error={}", name, key, e.getMessage());
        }
    }

    @Override
    public void clear() {
        tryClear();
    }

    /**
     * 캐시를 모두 비운다. 예외를 던지지 않고 L2까지 비웠는지를 돌려준다.
     * L1을 먼저 비우면 그 사이 조회가 L2의 이전 값을 L1에 다시 넣을 수 있어 L2부터 비운다.
     */
    boolean tryClear() {
        boolean cleared = true;
        try {
            redisCache.clear();
        } catch (Exception e) {
            cleared = false;
            log.warn("[Cache] '{}' L2 전체 무효화 실패: {}", name, e.getMessage());
        }
        if (caffeineCache != null) {
            caffeineCache.invalidateAll();
        }
        if (cleared) {
            log.info("[Cache] '{}' 캐시 전체 무효화 완료", name);
        }
        return cleared;
    }

    /** {@link RedisCache}의 protected 생성자에 접근하기 위한 내부 서브클래스. */
    private static class InternalRedisCache extends RedisCache {
        InternalRedisCache(String name, RedisCacheWriter cacheWriter, RedisCacheConfiguration config) {
            super(name, cacheWriter, config);
        }
    }
}
