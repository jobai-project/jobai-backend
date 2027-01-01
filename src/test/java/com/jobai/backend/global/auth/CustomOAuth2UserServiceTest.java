package com.jobai.backend.global.auth;

import com.jobai.backend.domain.member.entity.Member;
import com.jobai.backend.domain.member.repository.MemberRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.OAuth2User;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CustomOAuth2UserServiceTest {

    @Mock
    private MemberRepository memberRepository;

    @InjectMocks
    private CustomOAuth2UserService customOAuth2UserService;

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"email_verified\":false", ",\"email_verified\":null"})
    void rejectsLoginWhenEmailIsNotVerified(String verified) {
        assertThatThrownBy(() -> login(verified)).isInstanceOf(OAuth2AuthenticationException.class);

        verifyNoInteractions(memberRepository);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "\"true\""})
    void acceptsVerifiedEmail(String value) throws Exception {
        when(memberRepository.findByEmail("member@jobai.com")).thenReturn(Optional.of(Member.builder().build()));

        assertThat(login(",\"email_verified\":" + value).<String>getAttribute("email")).isEqualTo("member@jobai.com");
    }

    /** 구글 대신 로컬 서버가 사용자 정보를 돌려준다. */
    private OAuth2User login(String verified) throws Exception {
        byte[] body = ("{\"sub\":\"google-id\",\"name\":\"n\",\"email\":\"member@jobai.com\"" + verified + "}").getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var google = CommonOAuth2Provider.GOOGLE.getBuilder("google").clientId("id").clientSecret("secret")
                    .userInfoUri("http://127.0.0.1:" + server.getAddress().getPort() + "/userinfo").build();
            var token = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "t", Instant.now(), Instant.now().plusSeconds(60));
            return customOAuth2UserService.loadUser(new OAuth2UserRequest(google, token));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void existingMemberKeepsServiceNameOnLogin() {
        Member existingMember = Member.builder()
                .email("member@jobai.com")
                .name("Service Name")
                .provider("google")
                .providerId("google-id")
                .build();
        when(memberRepository.findByEmail("member@jobai.com"))
                .thenReturn(Optional.of(existingMember));

        Member result = customOAuth2UserService.saveIfNew(
                "member@jobai.com", "Google Name", "google", "google-id");

        assertThat(result).isSameAs(existingMember);
        assertThat(existingMember.getName()).isEqualTo("Service Name");
        verify(memberRepository, never()).save(any(Member.class));
    }

    @Test
    void newMemberStoresGoogleProfileOnFirstLogin() {
        when(memberRepository.findByEmail("new@jobai.com")).thenReturn(Optional.empty());
        when(memberRepository.save(any(Member.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Member result = customOAuth2UserService.saveIfNew(
                "new@jobai.com", "Google Name", "google", "google-id");

        ArgumentCaptor<Member> captor = ArgumentCaptor.forClass(Member.class);
        verify(memberRepository).save(captor.capture());
        Member savedMember = captor.getValue();
        assertThat(result).isSameAs(savedMember);
        assertThat(savedMember.getEmail()).isEqualTo("new@jobai.com");
        assertThat(savedMember.getName()).isEqualTo("Google Name");
        assertThat(savedMember.getProvider()).isEqualTo("google");
        assertThat(savedMember.getProviderId()).isEqualTo("google-id");
    }
}
