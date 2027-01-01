package com.jobai.backend.domain.privatejobposting.service;

import com.jobai.backend.domain.crawler.service.CollectResult.IncompleteReason;
import com.jobai.backend.domain.privatejobposting.entity.PrivateCrawlStatus;
import com.jobai.backend.domain.privatejobposting.repository.PrivateCrawlStatusRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CrawlStatusRecorderTest {

    private final PrivateCrawlStatusRepository repository = mock(PrivateCrawlStatusRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CrawlStatusRecorder recorder = new CrawlStatusRecorder(repository, registry);

    private double days(String company) {
        return registry.get("crawl.collect.incomplete.days").tag("company", company).gauge().value();
    }

    @Test
    @DisplayName("미완료면 회사와 이유를 지표로 남기고, 끝까지 받으면 0으로 돌아간다")
    void recordsReasonAndResets() {
        PrivateCrawlStatus status = new PrivateCrawlStatus("nhn");
        when(repository.findById("nhn")).thenReturn(Optional.of(status));

        recorder.record("nhn", IncompleteReason.MAX_PAGES, 250);
        assertThat(days("nhn")).isEqualTo(1);
        assertThat(status.getLastReason()).isEqualTo("MAX_PAGES");
        assertThat(registry.get("crawl.collect.incomplete").tags("company", "nhn", "reason", "MAX_PAGES").counter().count()).isEqualTo(1);

        recorder.record("nhn", null, 300);
        assertThat(days("nhn")).isZero();
        assertThat(status.getLastReason()).isNull();
    }

    @Test
    @DisplayName("날 단위로 센다: 같은 날 두 번은 하루, 그날 완료가 있었으면 세지 않는다")
    void countsDays() {
        LocalDate day = LocalDate.of(2027, 1, 1);
        PrivateCrawlStatus s = new PrivateCrawlStatus("a");
        s.recordIncomplete(day, "EMPTY");
        s.recordIncomplete(day, "EMPTY");
        assertThat(s.getIncompleteDays()).isEqualTo(1);
        s.recordIncomplete(day.plusDays(1), "EMPTY");
        assertThat(s.getIncompleteDays()).isEqualTo(2);
        s.recordComplete(day.plusDays(2));
        s.recordIncomplete(day.plusDays(2), "EMPTY");
        assertThat(s.getIncompleteDays()).isZero();
    }

    @Test
    @DisplayName("재시작하면 DB 에 남은 날 수로 지표를 되살린다")
    void restoresAfterRestart() {
        PrivateCrawlStatus s = new PrivateCrawlStatus("a");
        s.recordIncomplete(LocalDate.of(2027, 1, 1), "EMPTY");
        s.recordIncomplete(LocalDate.of(2027, 1, 2), "EMPTY");
        when(repository.findAll()).thenReturn(List.of(s));

        recorder.restoreGauges();

        assertThat(days("a")).isEqualTo(2);
    }

    @Test
    @DisplayName("같은 회사의 수집이 겹쳐도 먼저 읽은 미완료 기록이 완료 기록을 덮지 않는다")
    void doesNotOverwriteWithStaleStatus() throws Exception {
        // DB 처럼 읽을 때마다 새 객체를 준다
        AtomicReference<PrivateCrawlStatus> stored = new AtomicReference<>(new PrivateCrawlStatus("a"));
        CountDownLatch firstRead = new CountDownLatch(1);
        CountDownLatch secondSaved = new CountDownLatch(1);
        when(repository.findById("a")).thenAnswer(call -> {
            PrivateCrawlStatus copy = copyOf(stored.get());
            if (firstRead.getCount() > 0) {
                firstRead.countDown();
                secondSaved.await(500, TimeUnit.MILLISECONDS);   // 나중 수집이 끼어들 틈
            }
            return Optional.of(copy);
        });
        when(repository.save(any())).thenAnswer(call -> {
            stored.set(call.getArgument(0));
            if (stored.get().getLastCompleteDate() != null) secondSaved.countDown();
            return call.getArgument(0);
        });

        Thread incomplete = new Thread(() -> recorder.record("a", IncompleteReason.EMPTY, 0));
        incomplete.start();
        assertThat(firstRead.await(5, TimeUnit.SECONDS)).isTrue();
        Thread complete = new Thread(() -> recorder.record("a", null, 10));
        complete.start();
        incomplete.join(5000);
        complete.join(5000);

        assertThat(stored.get().getIncompleteDays()).isZero();
        assertThat(stored.get().getLastCompleteDate()).isNotNull();
    }

    private static PrivateCrawlStatus copyOf(PrivateCrawlStatus s) {
        PrivateCrawlStatus copy = new PrivateCrawlStatus(s.getCompany());
        for (String field : List.of("incompleteDays", "lastIncompleteDate", "lastCompleteDate", "lastReason")) {
            ReflectionTestUtils.setField(copy, field, ReflectionTestUtils.getField(s, field));
        }
        return copy;
    }

    @Test
    @DisplayName("상태 기록이 실패해도 예외를 밖으로 던지지 않는다")
    void neverBreaksCrawl() {
        when(repository.findById(any())).thenThrow(new IllegalStateException("DB"));
        assertThatCode(() -> recorder.record("a", null, 1)).doesNotThrowAnyException();
    }
}
