package ru.astrosoup.mineberries.auth.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("mineberries.auth")
public record AuthSettings(@DefaultValue("24h") Duration sessionLifetime,
                           @DefaultValue("1h") Duration challengeLifetime,
                           @DefaultValue("30s") Duration resendCooldown,
                           @DefaultValue("5") int attemptLimit) {
    public static final Duration CODE_LIFETIME = Duration.ofMinutes(2);

    public AuthSettings {
        if (sessionLifetime.compareTo(Duration.ofSeconds(1)) < 0 || challengeLifetime.compareTo(CODE_LIFETIME) < 0
                || resendCooldown.isNegative() || attemptLimit < 1) {
            throw new IllegalArgumentException("Invalid authentication timing or attempt configuration");
        }
    }
}
