package com.jobai.backend.domain.privatejobposting.service;

import com.jobai.backend.domain.privatejobposting.repository.JobClassifyUsageRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 공고 분류(직무·고용형태·지역) LLM 의 하루 호출 상한. 이력서 분석, 검색, 공고 요약에는 걸지 않는다.
 *
 * <p>상한을 넘은 공고는 분류되지 않은 채 남고, 다음 날 배치가 다시 분류한다.
 * 호출 수를 셀 수 없으면(DB 오류) 비용을 막는 쪽을 택해 호출하지 않는다.
 */
@Slf4j
@Component
public class JobClassifyLimiter {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final JobClassifyUsageRepository repository;
    private final int dailyLimit;
    private volatile LocalDate warnedOn;

    public JobClassifyLimiter(JobClassifyUsageRepository repository,
                              @Value("${job-classify.daily-call-limit:100}") int dailyLimit) {
        this.repository = repository;
        this.dailyLimit = dailyLimit;
    }

    /** LLM 을 부르기 직전에 한 번 부른다. true 면 호출 1회를 쓴 것으로 센다(호출이 실패해도 돌려주지 않는다). */
    public boolean tryAcquire() {
        LocalDate today = LocalDate.now(SEOUL);
        try {
            if (dailyLimit > 0 && repository.addCallWithin(today, dailyLimit) == 1) {
                return true;
            }
        } catch (RuntimeException e) {
            log.error("[분류상한] 호출 수를 기록하지 못해 분류를 건너뜁니다", e);
            return false;
        }
        if (!today.equals(warnedOn)) {
            warnedOn = today;
            log.warn("[분류상한] 하루 {}회를 다 써 오늘은 더 분류하지 않습니다. 남은 공고는 다음 날 분류합니다", dailyLimit);
        }
        return false;
    }
}
