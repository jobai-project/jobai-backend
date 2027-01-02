package com.jobai.backend.global.cache;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link PipelineCacheEvictionEvent} 수신 시 모든 캐시를 클리어한다.
 *
 * <p>실패한 캐시만 {@link #RETRY_INTERVAL} 간격으로 최대 {@link #MAX_ATTEMPTS}번까지 시도한다.
 * 이벤트는 배치·Kafka 스레드에서만 발행되므로 사용자 요청은 재시도를 기다리지 않는다.
 * Redis가 응답 없이 멈춰도 캐시 6개 × 500ms × 4번 + 대기 3초 = 약 15초면 끝난다.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Profile("!classify & !export & !collect")
public class CacheEvictionListener {

    static final int MAX_ATTEMPTS = 4;
    static final Duration RETRY_INTERVAL = Duration.ofSeconds(1);

    private final CacheManager cacheManager;

    @EventListener
    public void onPipelineComplete(PipelineCacheEvictionEvent event) {
        log.info("[CacheEviction] 파이프라인 완료 — 전체 캐시 무효화 시작");
        List<String> remaining = clear(cacheManager.getCacheNames());
        int attempts = 1;
        while (!remaining.isEmpty() && attempts < MAX_ATTEMPTS && waitBeforeRetry()) {
            remaining = clear(remaining);
            attempts++;
        }

        if (remaining.isEmpty()) {
            log.info("[CacheEviction] 전체 캐시 무효화 완료: {} ({}번째 시도)", cacheManager.getCacheNames(), attempts);
        } else {
            log.warn("[CacheEviction] 캐시 무효화 실패: {} ({}번 시도) — 이전 값이 만료될 때까지(최대 24시간) 보일 수 있음",
                    remaining, attempts);
        }
    }

    /** 비우지 못한 캐시 이름을 돌려준다. */
    private List<String> clear(Iterable<String> cacheNames) {
        List<String> failed = new ArrayList<>();
        for (String cacheName : cacheNames) {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache instanceof TwoLevelCache twoLevelCache) {
                if (!twoLevelCache.tryClear()) {
                    failed.add(cacheName);
                }
            } else if (cache != null) {
                cache.clear();
            }
        }
        return failed;
    }

    /** 앱 종료 등으로 중단되면 false를 돌려주고 더 시도하지 않는다. */
    private boolean waitBeforeRetry() {
        try {
            Thread.sleep(RETRY_INTERVAL.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
