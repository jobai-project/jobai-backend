package com.jobai.backend.global.config;

import com.jobai.backend.global.auth.JwtProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.websocket.servlet.WebSocketServletAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 진짜 서버와 STOMP 클라이언트로, 로그인한 사용자가 자기 알림만 받을 수 있는지 본다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = {WebSocketConfig.class, JwtProvider.class})
@ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
        WebMvcAutoConfiguration.class, JacksonAutoConfiguration.class, WebSocketServletAutoConfiguration.class})
@TestPropertySource(properties = "JWT_SECRET=test-jwt-secret-key-must-be-at-least-32-bytes-long")
class WebSocketAccessTest {

    private static final String QUEUE = "/user/queue/notifications";

    @LocalServerPort private int port;
    @Autowired private JwtProvider jwtProvider;
    @Autowired private SimpMessagingTemplate server;
    @Autowired private SimpUserRegistry users;
    private final List<WebSocketStompClient> clients = new ArrayList<>();

    @AfterEach
    void stop() {
        clients.forEach(WebSocketStompClient::stop);
    }

    @Test
    @DisplayName("로그인하지 않으면 연결할 수 없다")
    void rejectsAnonymous() {
        assertThatThrownBy(() -> connect(null)).isInstanceOf(java.util.concurrent.ExecutionException.class);
        assertThatThrownBy(() -> connect("accessToken=invalid")).isInstanceOf(java.util.concurrent.ExecutionException.class);
    }

    @Test
    @DisplayName("서버가 보낸 자기 알림만 받는다")
    void receivesOnlyOwnNotifications() throws Exception {
        BlockingQueue<String> a = subscribe(connect(cookie("a@example.com")), QUEUE);
        BlockingQueue<String> b = subscribe(connect(cookie("b@example.com")), QUEUE);
        waitUntil(() -> subscribed("a@example.com") && subscribed("b@example.com"));

        server.convertAndSendToUser("a@example.com", "/queue/notifications", "a 에게");

        assertThat(a.poll(5, TimeUnit.SECONDS)).isEqualTo("a 에게");
        assertThat(b.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @ParameterizedTest
    @DisplayName("자기 알림이 아닌 곳은 구독할 수 없다")
    @ValueSource(strings = {"/topic/all", "/queue/notifications", "/user/a@example.com/queue/notifications", "/user/queue/other"})
    void cannotSubscribeElsewhere(String destination) throws Exception {
        StompSession session = connect(cookie("b@example.com"));

        subscribe(session, destination);

        waitUntil(() -> !session.isConnected());
    }

    @ParameterizedTest
    @DisplayName("클라이언트는 메시지를 보낼 수 없다")
    @ValueSource(strings = {"/user/a@example.com/queue/notifications", "/topic/all", "/app/any"})
    void cannotSend(String destination) throws Exception {
        BlockingQueue<String> a = subscribe(connect(cookie("a@example.com")), QUEUE);
        waitUntil(() -> subscribed("a@example.com"));
        StompSession session = connect(cookie("b@example.com"));

        session.send(destination, "x");

        waitUntil(() -> !session.isConnected());
        assertThat(a.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    private String cookie(String email) {
        return "accessToken=" + jwtProvider.createAccessToken(email);
    }

    private StompSession connect(String cookie) throws Exception {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new StringMessageConverter());
        clients.add(client);
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        if (cookie != null) headers.add(HttpHeaders.COOKIE, cookie);
        return client.connectAsync("ws://127.0.0.1:" + port + "/ws/websocket", headers, new StompSessionHandlerAdapter() {
        }).get(5, TimeUnit.SECONDS);
    }

    private static BlockingQueue<String> subscribe(StompSession session, String destination) {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        session.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add((String) payload);
            }
        });
        return received;
    }

    private boolean subscribed(String email) {
        var user = users.getUser(email);
        return user != null && user.getSessions().stream().anyMatch(s -> !s.getSubscriptions().isEmpty());
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) Thread.sleep(50);
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
