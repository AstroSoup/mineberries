package ru.astrosoup.mineberries.auth.security;

import java.time.Duration;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

/** Defines the auth cookie names and writes the secure, host-only session cookie. */
public final class AuthCookies {
    public static final String SESSION_COOKIE = "__Host-mineberries_session";
    public static final String CSRF_COOKIE = "__Host-mineberries_csrf";
    public static final String CSRF_HEADER = "X-CSRF-Token";

    private AuthCookies() {}

    public static String cookie(HttpServletRequest request, String name) {
        String value = null;
        var cookies = request.getCookies();
        if (cookies == null) return null;
        for (var cookie : cookies) {
            if (name.equals(cookie.getName())) {
                if (value != null) return null;
                value = cookie.getValue();
            }
        }
        return value;
    }

    public static void setSessionCookie(HttpServletResponse response, String token, Duration maxAge) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(SESSION_COOKIE, token)
                .httpOnly(true).secure(true).sameSite("Strict").path("/").maxAge(maxAge).build().toString());
    }
}
