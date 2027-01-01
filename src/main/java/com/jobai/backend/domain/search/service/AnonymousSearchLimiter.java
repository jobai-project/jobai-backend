package com.jobai.backend.domain.search.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jobai.backend.global.apiPayload.code.GeneralErrorCode;
import com.jobai.backend.global.apiPayload.exception.GeneralException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 비로그인 검색 횟수를 제한한다. 검색마다 LLM·임베딩을 부를 수 있어 비용을 막기 위한 것이다.
 *
 * <p>주소별로 1분, 전체 합계로 하루(한국 시간)를 센다. 앱 메모리에 세므로 재시작하면 0부터 다시 세고,
 * 앱을 한 대만 띄우는 것을 전제로 한다.</p>
 */
@Slf4j
@Component
public class AnonymousSearchLimiter {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final boolean enabled;
    private final int perMinute;
    private final int perDay;
    private final Clock clock;

    private final Cache<String, AtomicInteger> minuteCounts = Caffeine.newBuilder()
            .expireAfterWrite(2, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .build();
    private LocalDate day;
    private int dayCount;

    @Autowired
    public AnonymousSearchLimiter(
            @Value("${search.anonymous-limit.enabled:true}") boolean enabled,
            @Value("${search.anonymous-limit.per-minute:10}") int perMinute,
            @Value("${search.anonymous-limit.per-day:1000}") int perDay) {
        this(enabled, perMinute, perDay, Clock.system(SEOUL));
    }

    AnonymousSearchLimiter(boolean enabled, int perMinute, int perDay, Clock clock) {
        this.enabled = enabled;
        this.perMinute = perMinute;
        this.perDay = perDay;
        this.clock = clock;
    }

    /** @throws GeneralException 한도를 넘으면 TOO_MANY_REQUESTS */
    public void check(String address) {
        if (!enabled) return;
        long minute = clock.millis() / 60_000;
        AtomicInteger count = minuteCounts.get(address + "|" + minute, key -> new AtomicInteger());
        if (count.incrementAndGet() > perMinute || !takeDaily()) {
            throw new GeneralException(GeneralErrorCode.TOO_MANY_REQUESTS);
        }
    }

    private synchronized boolean takeDaily() {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(day)) {
            day = today;
            dayCount = 0;
        }
        if (dayCount >= perDay) return false;
        if (++dayCount == perDay) {
            log.warn("[검색] 비로그인 검색이 하루 상한 {}회에 도달했습니다", perDay);
        }
        return true;
    }
}
