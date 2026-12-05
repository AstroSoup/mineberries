package ru.astrosoup.mineberries.auth.security;

import java.io.IOException;
import java.util.Collections;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;
import ru.astrosoup.mineberries.auth.config.AuthSettings;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.Sessions;

import static ru.astrosoup.mineberries.auth.security.AuthCookies.CSRF_COOKIE;
import static ru.astrosoup.mineberries.auth.security.AuthCookies.CSRF_HEADER;
import static ru.astrosoup.mineberries.auth.security.AuthCookies.SESSION_COOKIE;
import static ru.astrosoup.mineberries.auth.security.AuthCookies.cookie;

/** Configures cookie-based authentication, header-based CSRF checks, and route access rules. */
@Configuration
@EnableConfigurationProperties(AuthSettings.class)
@Slf4j
class AuthSecurity {

    @Bean
    CookieCsrfTokenRepository csrfTokens() {
        var repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieName(CSRF_COOKIE);
        repository.setHeaderName(CSRF_HEADER);
        repository.setCookieCustomizer(cookie -> cookie.path("/").secure(true).sameSite("Strict"));
        return repository;
    }

    @Bean
    @Order(1)
    SecurityFilterChain accountSecurity(HttpSecurity http, CookieCsrfTokenRepository csrf, Sessions sessions)
            throws Exception {
        return http.securityMatcher("/auth/**", "/account/**", "/orders/**", "/disputes/**", "/admin/**")
                // The cookie filter authenticates every request. Only the explicit auth
                // endpoints rotate CSRF; a protected GET must not clear the cookie.
                .sessionManagement(config -> config.disable())
                .securityContext(config -> config.securityContextRepository(new NullSecurityContextRepository()))
                .requestCache(config -> config.disable())
                .csrf(config -> config.csrfTokenRepository(csrf)
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler() {
                            @Override
                            public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
                                // Don't accept tokens in query strings or form bodies.
                                return request.getHeader(token.getHeaderName());
                            }
                        }))
                .logout(config -> config.disable())
                .addFilterAfter(new SessionCookieFilter(sessions), CsrfFilter.class)
                .exceptionHandling(config -> config
                        .authenticationEntryPoint((req, res, e) -> writeError(res, 401, "authentication_required"))
                        .accessDeniedHandler((req, res, e) -> writeError(res, 403, "access_denied")))
                .authorizeHttpRequests(config -> config
                        .requestMatchers("/auth/csrf", "/auth/challenges/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/auth/session").permitAll()
                        .requestMatchers(HttpMethod.DELETE, "/auth/session").permitAll()
                        .requestMatchers(HttpMethod.GET, "/auth/session").authenticated()
                        .requestMatchers("/account/**").authenticated()
                        .requestMatchers("/admin/users/**", "/admin/roles/**", "/admin/permissions", "/admin/catalog/**",
                                "/admin/warehouses/**", "/admin/couriers/**", "/admin/disputes/**", "/admin/incidents/**",
                                "/admin/notifications/**", "/admin/logs", "/orders/{orderId}/disputes", "/disputes/**").authenticated()
                        .requestMatchers(HttpMethod.GET,
                                "/orders", "/orders/{orderId}", "/orders/{orderId}/history",
                                "/admin/orders", "/admin/orders/{orderId}", "/admin/orders/{orderId}/history",
                                "/orders/{orderId}/payment", "/admin/orders/{orderId}/payment")
                        .authenticated()
                        .requestMatchers(HttpMethod.GET, "/orders/{orderId}/tracking", "/admin/orders/{orderId}/tracking",
                                "/admin/orders/{orderId}/logistics", "/orders/{orderId}/events").authenticated()
                        .requestMatchers(HttpMethod.POST, "/orders", "/orders/{orderId}/cancel",
                                "/admin/orders/{orderId}/parcel/release").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/orders/{orderId}/offer", "/orders/{orderId}/receipt",
                                "/admin/orders/{orderId}/force-completion", "/admin/orders/{orderId}/loss-compensation").authenticated()
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain otherResources(HttpSecurity http) throws Exception {
        return http.sessionManagement(config -> config.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(config -> config.disable())
                .logout(config -> config.disable())
                .authorizeHttpRequests(config -> config
                        .requestMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs.yaml", "/actuator/health", "/catalog/**").permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    private static void writeError(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/problem+json");
        response.getWriter().write("{\"status\":" + status + ",\"code\":\"" + code + "\"}");
    }

    /** Resolves a live session cookie to a principal without putting the token in the security context. */
    private static final class SessionCookieFilter extends OncePerRequestFilter {
        private final Sessions sessions;

        private SessionCookieFilter(Sessions sessions) {
            this.sessions = sessions;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            SessionIdentity identity;
            try {
                identity = sessions.authenticate(cookie(request, SESSION_COOKIE));
            } catch (RuntimeException e) {
                log.error("Session authentication could not access its data");
                writeError(response, 500, "internal_error");
                return;
            }
            if (identity != null) {
                var context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        identity, null, Collections.emptyList()));
                SecurityContextHolder.setContext(context);
            }
            chain.doFilter(request, response);
        }
    }
}
