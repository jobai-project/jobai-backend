package com.jobai.backend.global.config;

import com.jobai.backend.domain.member.repository.MemberRepository;
import com.jobai.backend.domain.notification.controller.notificationController;
import com.jobai.backend.domain.notification.service.LambdaNotificationService;
import com.jobai.backend.domain.search.controller.JobSearchController;
import com.jobai.backend.domain.search.service.AnonymousSearchLimiter;
import com.jobai.backend.domain.search.service.JobSearchService;
import com.jobai.backend.global.auth.CookieProvider;
import com.jobai.backend.global.auth.CustomOAuth2UserService;
import com.jobai.backend.global.auth.FrontendRedirectUriResolver;
import com.jobai.backend.global.auth.JwtAuthenticationFilter;
import com.jobai.backend.global.auth.JwtProvider;
import com.jobai.backend.global.auth.OAuth2SuccessHandler;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({JobSearchController.class, notificationController.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, AnonymousSearchLimiter.class})
@ActiveProfiles("test")
@TestPropertySource(properties = {"search.anonymous-limit.per-minute=2", "search.anonymous-limit.per-day=100"})
class PublicApiLimitTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private MemberRepository memberRepository;
    @MockitoBean private JwtProvider jwtProvider;
    @MockitoBean private CookieProvider cookieProvider;
    @MockitoBean private CustomOAuth2UserService customOAuth2UserService;
    @MockitoBean private OAuth2SuccessHandler oAuth2SuccessHandler;
    @MockitoBean private FrontendRedirectUriResolver frontendRedirectUriResolver;
    @MockitoBean private JobSearchService jobSearchService;
    @MockitoBean private LambdaNotificationService lambdaNotificationService;

    @Test
    @DisplayName("검색: 비로그인은 한도를 넘으면 429, 로그인 사용자는 제한하지 않는다")
    void limitsOnlyAnonymousSearch() throws Exception {
        when(jwtProvider.validateToken("token")).thenReturn(true);
        when(jwtProvider.getEmailFromToken("token")).thenReturn("user@example.com");
        when(memberRepository.existsByEmail("user@example.com")).thenReturn(true);

        mockMvc.perform(search()).andExpect(status().isOk());
        mockMvc.perform(search()).andExpect(status().isOk());
        mockMvc.perform(search()).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("COMMON_429_001"));
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(search().cookie(new Cookie(CookieProvider.ACCESS_TOKEN_COOKIE_NAME, "token")))
                    .andExpect(status().isOk());
        }

        verify(jobSearchService, times(7)).search(any(), anyInt(), anyInt(), any());
    }

    @Test
    @DisplayName("lambda-test: 비로그인 401, 일반 사용자 403, 관리자 200")
    void lambdaTestIsAdminOnly() throws Exception {
        mockMvc.perform(lambda()).andExpect(status().isUnauthorized());
        mockMvc.perform(lambda().with(authentication(new TestingAuthenticationToken("u", null, "ROLE_USER"))))
                .andExpect(status().isForbidden());
        verify(lambdaNotificationService, never()).sendMatchNotification(any(), any(), anyInt());

        mockMvc.perform(lambda().with(authentication(new TestingAuthenticationToken("a", null, "ROLE_USER", "ROLE_ADMIN"))))
                .andExpect(status().isOk());
        verify(lambdaNotificationService).sendMatchNotification("n", "c", 1);
    }

    private static MockHttpServletRequestBuilder search() {
        return get("/api/search/jobs").param("query", "q").param("page", "0").param("size", "5");
    }

    private static MockHttpServletRequestBuilder lambda() {
        return post("/api/v1/notification/lambda-test").contentType(MediaType.APPLICATION_JSON)
                .content("{\"userName\":\"n\",\"companyName\":\"c\",\"score\":1}");
    }
}
