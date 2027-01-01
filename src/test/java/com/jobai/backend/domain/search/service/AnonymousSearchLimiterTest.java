package com.jobai.backend.domain.search.service;

import com.jobai.backend.global.apiPayload.code.GeneralErrorCode;
import com.jobai.backend.global.apiPayload.exception.GeneralException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnonymousSearchLimiterTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final Clock clock = mock(Clock.class);

    @Test
    @DisplayName("주소별로 1분 한도를 넘으면 막고, 다른 주소와 다음 1분은 허용한다")
    void perAddressPerMinute() {
        AnonymousSearchLimiter limiter = limiter(true, 2, 100);

        assertThat(allowed(limiter, "1.1.1.1", 5)).isEqualTo(2);
        assertThat(allowed(limiter, "2.2.2.2", 5)).isEqualTo(2);

        at("2027-01-01T00:01:00Z");
        assertThat(allowed(limiter, "1.1.1.1", 5)).isEqualTo(2);
    }

    @Test
    @DisplayName("여러 주소를 합쳐도 하루 합계를 넘지 못하고, 한국 시간 자정에 다시 센다")
    void totalPerDay() {
        AnonymousSearchLimiter limiter = limiter(true, 10, 3);

        int count = 0;
        for (int i = 0; i < 10; i++) count += allowed(limiter, "10.0.0." + i, 1);
        assertThat(count).isEqualTo(3);

        at("2027-01-01T14:59:59Z");
        assertThat(allowed(limiter, "3.3.3.3", 1)).isZero();
        at("2027-01-01T15:00:00Z");
        assertThat(allowed(limiter, "3.3.3.3", 1)).isEqualTo(1);
    }

    @Test
    @DisplayName("끄면 제한하지 않는다")
    void disabled() {
        assertThat(allowed(limiter(false, 1, 1), "1.1.1.1", 50)).isEqualTo(50);
    }

    private AnonymousSearchLimiter limiter(boolean enabled, int perMinute, int perDay) {
        when(clock.getZone()).thenReturn(SEOUL);
        at("2027-01-01T00:00:00Z");
        return new AnonymousSearchLimiter(enabled, perMinute, perDay, clock);
    }

    private void at(String instant) {
        when(clock.instant()).thenReturn(Instant.parse(instant));
        when(clock.millis()).thenReturn(Instant.parse(instant).toEpochMilli());
    }

    private static int allowed(AnonymousSearchLimiter limiter, String address, int tries) {
        int ok = 0;
        for (int i = 0; i < tries; i++) {
            try {
                limiter.check(address);
                ok++;
            } catch (GeneralException e) {
                assertThat(e.getErrorCode()).isEqualTo(GeneralErrorCode.TOO_MANY_REQUESTS);
            }
        }
        return ok;
    }
}
