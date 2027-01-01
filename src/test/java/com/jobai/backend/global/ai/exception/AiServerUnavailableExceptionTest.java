package com.jobai.backend.global.ai.exception;

import com.jobai.backend.global.ai.client.AiScoringClient;
import com.jobai.backend.global.ai.dto.ScorePrivateRequest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** 실제 HTTP 호출에서 나오는 예외로 일시 장애 분류를 확인한다. */
class AiServerUnavailableExceptionTest {

    private static final String OK = "{\"score\":80,\"above_threshold\":true}";

    private final CircuitBreaker circuitBreaker = CircuitBreaker.ofDefaults("test");
    private MockWebServer server;
    private AiScoringClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
        client = new AiScoringClient(WebClient.builder()
                .baseUrl(server.url("/").toString())
                .clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create().responseTimeout(Duration.ofMillis(300))))
                .build(), circuitBreaker, new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    @DisplayName("연결 거부, 응답 지연, 연결 끊김, 5xx, 서킷 열림은 일시 장애다")
    void 일시장애() throws IOException {
        server.enqueue(new MockResponse().setResponseCode(503));
        assertUnavailable();
        server.enqueue(ok().setHeadersDelay(1, TimeUnit.SECONDS));
        assertUnavailable();
        server.enqueue(ok().setBodyDelay(1, TimeUnit.SECONDS));
        assertUnavailable();
        server.enqueue(ok().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
        assertUnavailable();

        server.shutdown();
        assertUnavailable();

        circuitBreaker.transitionToOpenState();
        assertUnavailable();
    }

    @Test
    @DisplayName("4xx와 응답 형식 오류는 일시 장애가 아니다")
    void 일시장애아님() {
        for (int status : new int[]{400, 404, 422, 429}) {
            server.enqueue(new MockResponse().setResponseCode(status));
            assertThat(call()).isInstanceOf(AiClientException.class);
        }
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody("{broken"));
        assertThat(call()).isNotInstanceOf(AiServerUnavailableException.class);
    }

    private static MockResponse ok() {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(OK);
    }

    private void assertUnavailable() {
        assertThat(call()).isInstanceOf(AiServerUnavailableException.class);
    }

    private RuntimeException call() {
        ScorePrivateRequest request = new ScorePrivateRequest("jd", List.of(0.1), List.of(0.1), List.of("Java"), 1);
        return AiServerUnavailableException.wrapIfUnavailable(
                catchThrowableOfType(RuntimeException.class, () -> client.scorePrivate(request).block()));
    }
}
