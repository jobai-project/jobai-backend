package com.jobai.backend.domain.matching.service;

import com.jobai.backend.global.kafka.event.ScoringRequestEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kafka 스코어링 실행(pipelineRunId)의 완료 건수를 Redis에 기록하고, 전부 끝나면 배치 알림을 1회 발송한다.
 * 성공은 점수 저장 후, 실패는 재시도가 모두 끝나 DLT로 보낸 후 또는 발행에 실패했을 때 기록한다.
 */
@Slf4j
@Component
@Profile("kafka")
@RequiredArgsConstructor
public class ScoringCompletionTracker {

    private static final Duration TTL = Duration.ofHours(24);

    /**
     * 처리됨 표시와 카운터 증가를 한 번에 수행한다. 도중에 앱이 죽어도 한쪽만 남지 않는다.
     * 같은 이벤트가 다시 오면 카운터는 그대로 두고 완료 여부만 다시 확인한다.
     * 이번 발행 대상이 아닌 이벤트(같은 실행의 이전 발행분)는 세지 않는다.
     * 반환값: 전체가 끝났으면 1, 아니면 0.
     */
    private static final RedisScript<Long> RECORD = new DefaultRedisScript<>("""
            local processed, completed, failed, total, targets = KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5]
            if redis.call('EXISTS', targets) == 1 and redis.call('SISMEMBER', targets, ARGV[1]) == 0 then return 0 end
            if redis.call('SADD', processed, ARGV[1]) == 1 then
                redis.call('INCR', completed)
                if ARGV[2] == 'false' then redis.call('INCR', failed) end
                for i = 1, 3 do redis.call('EXPIRE', KEYS[i], ARGV[3]) end
            end
            local expected = tonumber(redis.call('GET', total) or '')
            local done = tonumber(redis.call('GET', completed) or '0')
            if expected and done >= expected then return 1 end
            return 0
            """, Long.class);

    /**
     * 준비해 둔 대상 목록으로 교체하면서 이전 발행의 기록을 한 번에 지운다.
     * result가 있으면 이미 알림을 보낸 실행이므로 result와 담당 기록은 남긴다.
     */
    private static final RedisScript<Long> START = new DefaultRedisScript<>("""
            redis.call('RENAME', KEYS[1], KEYS[2])
            redis.call('EXPIRE', KEYS[2], ARGV[3])
            redis.call('DEL', KEYS[3], KEYS[4], KEYS[5])
            if redis.call('EXISTS', KEYS[6]) == 0 then redis.call('DEL', KEYS[7]) end
            redis.call('SET', KEYS[8], ARGV[1], 'EX', ARGV[3])
            redis.call('SET', KEYS[9], ARGV[2], 'EX', ARGV[3])
            return 1
            """, Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final BatchNotificationHelper batchNotificationHelper;

    /** 이 앱에서 완료 처리 중인 실행. 알림이 길어져 같은 메시지가 다른 Consumer로 넘어와도 겹치지 않게 한다. */
    private final Set<String> completing = ConcurrentHashMap.newKeySet();

    /**
     * 실행을 시작한다. 반드시 이벤트 발행 전에 호출한다. 같은 pipelineRunId로 다시 호출하면 처음부터 다시 센다.
     * 이전 발행분이 아직 처리 중이어도 안전하다. 대상이면 이번에 새로 발행한 메시지가 기록을 다시 남기고,
     * 대상이 아니면 이미 점수가 있는 것이므로 셀 필요가 없다.
     */
    void startRun(String pipelineRunId, Collection<String> eventIds) {
        String prefix = "jobai:scoring:" + pipelineRunId;
        String stagingKey = prefix + ":targets:next";
        stringRedisTemplate.delete(stagingKey);
        stringRedisTemplate.opsForSet().add(stagingKey, eventIds.toArray(String[]::new));
        stringRedisTemplate.execute(START,
                List.of(stagingKey, prefix + ":targets", prefix + ":processed", prefix + ":completed",
                        prefix + ":failed", prefix + ":result", prefix + ":notifier",
                        prefix + ":total", prefix + ":startMs"),
                String.valueOf(eventIds.size()), String.valueOf(System.currentTimeMillis()),
                String.valueOf(TTL.toSeconds()));
    }

    /** 이벤트 하나가 최종적으로 끝났음을 기록한다. 같은 이벤트로 여러 번 호출해도 1건으로 센다. */
    public void record(ScoringRequestEvent event, boolean success) {
        record(event.pipelineRunId(), eventId(event.resumeId(), event.postingId()), success);
    }

    void record(String pipelineRunId, String eventId, boolean success) {
        if (pipelineRunId == null) return;

        String prefix = "jobai:scoring:" + pipelineRunId;

        Long finished = stringRedisTemplate.execute(RECORD,
                List.of(prefix + ":processed", prefix + ":completed", prefix + ":failed", prefix + ":total",
                        prefix + ":targets"),
                eventId, String.valueOf(success), String.valueOf(TTL.toSeconds()));
        if (Long.valueOf(1).equals(finished)) {
            if (!completing.add(pipelineRunId)) return;
            try {
                complete(pipelineRunId, prefix, eventId);
            } finally {
                completing.remove(pipelineRunId);
            }
        }
    }

    static String eventId(Long resumeId, Long postingId) {
        return resumeId + ":" + postingId;
    }

    /**
     * 완료를 처음 확인한 이벤트가 알림을 담당하고, 발송 후 result를 남긴다.
     * 발송 도중 앱이 죽으면 같은 이벤트가 다시 전달될 때 담당이 일치하므로 이어서 발송한다.
     */
    private void complete(String pipelineRunId, String prefix, String eventId) {
        String resultKey = prefix + ":result";
        if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(resultKey))) return;

        String notifierKey = prefix + ":notifier";
        boolean claimed = Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setIfAbsent(notifierKey, eventId, TTL));
        if (!claimed && !eventId.equals(stringRedisTemplate.opsForValue().get(notifierKey))) return;

        String total = stringRedisTemplate.opsForValue().get(prefix + ":total");
        String failed = stringRedisTemplate.opsForValue().get(prefix + ":failed");
        String startMs = stringRedisTemplate.opsForValue().get(prefix + ":startMs");
        String result = String.format("Kafka 스코어링 전체 완료: %s건 처리, 실패 %s건 (총 소요: %dms)",
                total, failed != null ? failed : "0",
                startMs != null ? System.currentTimeMillis() - Long.parseLong(startMs) : 0);
        log.info("[벤치마크] {}", result);
        log.info("[Kafka 스코어링] 파이프라인 완료: pipelineRunId={}, total={}", pipelineRunId, total);

        try {
            batchNotificationHelper.sendNotificationsForExistingScores();
            log.info("[Kafka 스코어링] 배치 알림 발송 완료");
        } catch (Exception e) {
            log.warn("[Kafka 스코어링] 배치 알림 발송 실패: {}", e.getMessage(), e);
        }
        stringRedisTemplate.opsForValue().set(resultKey, result, TTL);
    }
}
