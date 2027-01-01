package com.jobai.backend.domain.privatejobposting.service;

import com.jobai.backend.domain.crawler.service.CollectResult.IncompleteReason;
import com.jobai.backend.domain.privatejobposting.entity.PrivateCrawlStatus;
import com.jobai.backend.domain.privatejobposting.repository.PrivateCrawlStatusRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 미완료 수집을 로그·지표·DB 에 남긴다. 미완료인 동안에는 공고를 마감하지 않으므로,
 * 계속 미완료인 회사는 끝난 공고가 계속 열려 있게 된다.
 *
 * <ul>
 *   <li>{@code crawl.collect.incomplete.days{company}}: 며칠째 미완료인지. 0 이면 정상</li>
 *   <li>{@code crawl.collect.incomplete{company,reason}}: 미완료 횟수</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CrawlStatusRecorder {

    /** 이 날 수부터는 사람이 봐야 하는 상태로 보고 error 로 남긴다. */
    private static final int ALERT_DAYS = 3;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final PrivateCrawlStatusRepository repository;
    private final MeterRegistry meterRegistry;
    private final Map<String, AtomicInteger> gauges = new ConcurrentHashMap<>();

    /** 재시작 직후에도 다음 수집을 기다리지 않고 지표가 보이게 한다. */
    @EventListener(ApplicationReadyEvent.class)
    public void restoreGauges() {
        try {
            repository.findAll().forEach(this::updateGauge);
        } catch (RuntimeException e) {
            log.warn("[수집상태] 지표 복원 실패: {}", e.getMessage());
        }
    }

    /**
     * 수동 수집과 새벽 수집이 겹칠 때 먼저 읽은 상태로 나중 기록을 덮지 않도록 한 번에 하나씩 처리한다.
     * 앱을 한 대만 띄우는 것을 전제로 한다.
     *
     * @param reason 미완료 이유. 끝까지 받았으면 null
     */
    public synchronized void record(String company, IncompleteReason reason, int collected) {
        try {
            PrivateCrawlStatus status = repository.findById(company).orElseGet(() -> new PrivateCrawlStatus(company));
            LocalDate today = LocalDate.now(SEOUL);
            if (reason == null) {
                status.recordComplete(today);
            } else {
                status.recordIncomplete(today, reason.name());
                Counter.builder("crawl.collect.incomplete")
                        .description("목록을 끝까지 받았다고 확신할 수 없던 수집 횟수")
                        .tags("company", company, "reason", reason.name())
                        .register(meterRegistry).increment();
            }
            repository.save(status);
            updateGauge(status);
            if (reason != null) {
                logIncomplete(status, collected);
            }
        } catch (RuntimeException e) {
            // 상태 기록이 실패해도 수집·저장 결과에는 영향을 주지 않는다
            log.error("[수집상태] [{}] 기록 실패 (이유={}): {}", company, reason, e.getMessage(), e);
        }
    }

    private void logIncomplete(PrivateCrawlStatus s, int collected) {
        String message = "[수집미완료] company={} reason={} collected={} incompleteDays={} lastComplete={} — 안 보인 공고를 마감하지 않음";
        Object[] args = {s.getCompany(), s.getLastReason(), collected, s.getIncompleteDays(), s.getLastCompleteDate()};
        if (s.getIncompleteDays() >= ALERT_DAYS) {
            log.error(message, args);
        } else {
            log.warn(message, args);
        }
    }

    private void updateGauge(PrivateCrawlStatus status) {
        gauges.computeIfAbsent(status.getCompany(), company -> {
            AtomicInteger days = new AtomicInteger();
            Gauge.builder("crawl.collect.incomplete.days", days, AtomicInteger::get)
                    .description("목록을 끝까지 받지 못한 상태가 이어진 날 수")
                    .tag("company", company)
                    .register(meterRegistry);
            return days;
        }).set(status.getIncompleteDays());
    }
}
