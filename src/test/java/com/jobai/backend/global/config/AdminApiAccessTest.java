package com.jobai.backend.global.config;

import com.jobai.backend.domain.member.repository.MemberRepository;
import com.jobai.backend.global.auth.CookieProvider;
import com.jobai.backend.global.auth.CustomOAuth2UserService;
import com.jobai.backend.global.auth.JwtAuthenticationFilter;
import com.jobai.backend.global.auth.JwtProvider;
import com.jobai.backend.global.auth.FrontendRedirectUriResolver;
import com.jobai.backend.global.auth.OAuth2SuccessHandler;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 관리용 API 는 관리자만 호출할 수 있다. 실제 작업이 실행되지 않도록 같은 경로의 가짜 컨트롤러를 쓴다. */
@WebMvcTest(AdminApiAccessTest.Stub.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, AdminApiAccessTest.Stub.class})
@ActiveProfiles("test")
@TestPropertySource(properties = "app.auth.admin-emails=admin@example.com, second@example.com")
class AdminApiAccessTest {

    @RestController
    static class Stub {
        @RequestMapping({"/api/v1/scheduler/**", "/api/v1/admin/**", "/api/v1/home/latest-jobs"})
        String ok() {
            return "ok";
        }
    }

    @Autowired private MockMvc mockMvc;
    @MockitoBean private MemberRepository memberRepository;
    @MockitoBean private JwtProvider jwtProvider;
    @MockitoBean private CookieProvider cookieProvider;
    @MockitoBean private CustomOAuth2UserService customOAuth2UserService;
    @MockitoBean private OAuth2SuccessHandler oAuth2SuccessHandler;
    @MockitoBean private FrontendRedirectUriResolver frontendRedirectUriResolver;

    @ParameterizedTest(name = "{0} {1}")
    @DisplayName("비로그인 401, 일반 사용자 403, 관리자 200")
    @CsvSource({
            "POST, /api/v1/scheduler/collect",
            "POST, /api/v1/scheduler/daily-pipeline",
            "GET,  /api/v1/scheduler/status",
            "POST, /api/v1/admin/job-sync",
            "POST, /api/v1/admin/job-sync/"})
    void onlyAdmin(String method, String path) throws Exception {
        expect(method, path, null, 401);
        expect(method, path, "user@example.com", 403);
        expect(method, path, "admin@example.com", 200);
        expect(method, path, "second@example.com", 200);
    }

    @ParameterizedTest(name = "{0} → {1}")
    @DisplayName("관리자라도 허용하지 않은 사이트에서 온 요청은 거절한다")
    @CsvSource({
            "https://app.jobai.site,             200",
            "https://other.example.com,          403",
            "https://app.jobai.site.example.com, 403",
            "null,                               403"})
    void rejectsOtherSites(String origin, int status) throws Exception {
        loginAs("admin@example.com");

        mockMvc.perform(request(HttpMethod.POST, "/api/v1/scheduler/collect")
                        .header(HttpHeaders.ORIGIN, origin)
                        .cookie(new Cookie(CookieProvider.ACCESS_TOKEN_COOKIE_NAME, "token")))
                .andExpect(status().is(status));
    }

    @ParameterizedTest
    @DisplayName("공개 API 는 그대로 열려 있다")
    @CsvSource("GET, /api/v1/home/latest-jobs")
    void publicStaysOpen(String method, String path) throws Exception {
        expect(method, path, null, 200);
    }

    private void expect(String method, String path, String email, int status) throws Exception {
        loginAs(email);
        var call = request(HttpMethod.valueOf(method), path);
        if (email != null) call.cookie(new Cookie(CookieProvider.ACCESS_TOKEN_COOKIE_NAME, "token"));
        mockMvc.perform(call).andExpect(status().is(status));
    }

    private void loginAs(String email) {
        when(jwtProvider.validateToken("token")).thenReturn(true);
        when(jwtProvider.getEmailFromToken("token")).thenReturn(email);
        when(memberRepository.existsByEmail(any())).thenReturn(true);
    }
}
