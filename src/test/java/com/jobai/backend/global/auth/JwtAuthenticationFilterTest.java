package com.jobai.backend.global.auth;

import com.jobai.backend.domain.member.repository.MemberRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JwtAuthenticationFilterTest {

    private final JwtProvider jwtProvider = mock(JwtProvider.class);
    private final MemberRepository memberRepository = mock(MemberRepository.class);
    private final JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtProvider, memberRepository);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void authenticatesOnlyWhenTokenOwnerStillExists() throws Exception {
        MockHttpServletRequest request = requestWithAccessToken();
        when(jwtProvider.validateToken("valid-token")).thenReturn(true);
        when(jwtProvider.getEmailFromToken("valid-token")).thenReturn("member@example.com");
        when(memberRepository.existsByEmail("member@example.com")).thenReturn(true);

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                .isEqualTo("member@example.com");
        verify(memberRepository).existsByEmail("member@example.com");
    }

    @Test
    void grantsAdminRoleOnlyToConfiguredEmails() throws Exception {
        when(jwtProvider.validateToken("valid-token")).thenReturn(true);
        when(jwtProvider.getEmailFromToken("valid-token")).thenReturn("member@example.com");
        when(memberRepository.existsByEmail("member@example.com")).thenReturn(true);

        assertThat(authorities()).containsExactly("ROLE_USER");   // 설정하지 않으면 관리자가 없다

        ReflectionTestUtils.setField(filter, "adminEmails", Set.of("other@example.com"));
        assertThat(authorities()).containsExactly("ROLE_USER");

        ReflectionTestUtils.setField(filter, "adminEmails", Set.of("member@example.com"));
        assertThat(authorities()).containsExactly("ROLE_USER", "ROLE_ADMIN");
    }

    private List<String> authorities() throws Exception {
        filter.doFilter(requestWithAccessToken(), new MockHttpServletResponse(), new MockFilterChain());
        return SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).toList();
    }

    @Test
    void doesNotAuthenticateDeletedMemberToken() throws Exception {
        MockHttpServletRequest request = requestWithAccessToken();
        when(jwtProvider.validateToken("valid-token")).thenReturn(true);
        when(jwtProvider.getEmailFromToken("valid-token")).thenReturn("deleted@example.com");
        when(memberRepository.existsByEmail("deleted@example.com")).thenReturn(false);

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(memberRepository).existsByEmail("deleted@example.com");
    }

    private MockHttpServletRequest requestWithAccessToken() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(CookieProvider.ACCESS_TOKEN_COOKIE_NAME, "valid-token"));
        return request;
    }
}
