package com.jobai.backend.global.config;

import com.jobai.backend.global.auth.CustomOAuth2UserService;
import com.jobai.backend.global.auth.OAuth2SuccessHandler;
import com.jobai.backend.global.auth.JwtAuthenticationFilter;
import com.jobai.backend.global.auth.OAuth2FrontendRedirectFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
@Profile("!local")
public class SecurityConfig {
    private final OAuth2FrontendRedirectFilter oAuth2FrontendRedirectFilter;

    private final CustomOAuth2UserService customOAuth2UserService;
    private final OAuth2SuccessHandler oAuth2SuccessHandler;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    /**
     * actuator 전용 체인. actuator는 management.server.port(9090)에서만 서비스되고
     * 그 포트는 보안그룹에서 모니터링 인스턴스에만 열려 있으므로, Prometheus가
     * 스크랩할 수 있도록 인증을 요구하지 않는다.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain actuatorSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher(EndpointRequest.toAnyEndpoint())
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());

        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                // 1. CSRF 비활성화
                .csrf(AbstractHttpConfigurer::disable)

                // 2. 기본 로그인 폼 및 HTTP Basic 인증창 비활성화
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)

                // 3. 세션 관리 정책을 STATELESS로 설정
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )

                // 4. URL별 권한 제어 설정
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/auth/me").authenticated()
                        // 운영용 API. 관리자는 app.auth.admin-emails 로 정한다
                        .requestMatchers("/api/v1/admin/**", "/api/v1/scheduler/**").hasRole("ADMIN")
                        // 무조건 허용할 경로들
                        .requestMatchers(
                                "/swagger-ui/**",      // Swagger HTML 및 내부 리소스 폴더
                                "/v3/api-docs/**",     // SpringDoc이 생성하는 Open-API JSON 규격 주소
                                "/swagger-ui.html",     // 리다이렉트용 기본 주소
                                "/login/oauth2/**", // OAuth2 인증 엔드포인트 허용
                                "/api/v1/auth/login/**", // 로그인 URL 조회는 인증 없이 접근 가능
                                "/api/v1/home/latest-jobs", // 비로그인 사용자용 최신순 공고 공개 API
                                "/api/v1/home/scrap-rankings", // 실시간 스크랩 순위 공개 API
                                "/api/v1/home/tech-cards",  // IT 인사이트 카드 공개 API
                                "/api/v1/private-jobs/**",  // private-jobs API
                                "/api/search/**",           // 검색 API
                                "/ws/**"                    // WebSocket/SockJS handshake and fallback transports
                        ).permitAll()
                        .requestMatchers("/api/v1/notification/lambda-test").hasRole("ADMIN")
                        .anyRequest().authenticated() // 위에서 명시한 경로 외의 모든 요청은 무조건 인증(로그인)을 거쳐야 함
                )

                .exceptionHandling(exception -> exception
                        .defaultAuthenticationEntryPointFor(
                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                PathPatternRequestMatcher.withDefaults().matcher("/api/**")
                        )
                        // 기본 처리기는 /error 로 다시 보내는데, 거기서는 인증이 풀려 403 이 로그인 이동으로 바뀐다
                        .accessDeniedHandler((request, response, e) -> response.setStatus(HttpStatus.FORBIDDEN.value()))
                )

                // CORS 설정 연결
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .addFilterBefore(oAuth2FrontendRedirectFilter, OAuth2AuthorizationRequestRedirectFilter.class)

                        // 5. OAuth2 로그인 설정 추가
                .oauth2Login(oauth2 -> oauth2
                        .userInfoEndpoint(userInfo -> userInfo
                                        .userService(customOAuth2UserService)
                                )
                        .successHandler(oAuth2SuccessHandler)
                )
                // 6. JWT 필터 추가
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    // 2. CORS 상세 설정 Bean 생성
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();

        // 허용할 오리진 추가
        configuration.setAllowedOrigins(Arrays.asList(
                "http://localhost:5173",
                "http://localhost:5137",
                "http://api.jobai.site:8080",
                "http://api.jobai.site",
                "https://api.jobai.site",
                "https://jobai.site",
                "https://app.jobai.site"
        ));
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList("*"));
        configuration.setAllowCredentials(true); // 쿠키 전송 허용

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
