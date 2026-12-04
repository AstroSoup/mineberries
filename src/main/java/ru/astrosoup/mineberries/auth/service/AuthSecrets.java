package ru.astrosoup.mineberries.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Generates session tokens and six-digit OTPs, and computes their stored verifiers.
 * Passwords use salted PBKDF2; OTP verifiers use a keyed digest bound to the challenge ID.
 */
@Component
public class AuthSecrets {
    private static final Pattern ENCODED_PASSWORD = Pattern.compile("\\{pbkdf2-v58}[0-9a-f]{96}");
    private static final String PASSWORD_ID = "{pbkdf2-v58}";
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final Pbkdf2PasswordEncoder passwords = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec codeKey;
    private final String dummyPassword;

    AuthSecrets(@Value("${mineberries.auth.otp-key:}") String configuredKey) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(configuredKey);
        } catch (IllegalArgumentException e) {
            throw invalidKey();
        }
        if (key.length < 32) throw invalidKey();
        codeKey = new SecretKeySpec(key, "HmacSHA256");
        dummyPassword = passwords.encode(newSessionToken());
    }

    /** Hashes a validated platform password for a credential change. */
    public String passwordHash(String password) {
        return PASSWORD_ID + passwords.encode(password);
    }

    public boolean matchesPassword(String password, String digest) {
        boolean recognized = digest != null && ENCODED_PASSWORD.matcher(digest).matches();
        return passwords.matches(password, recognized ? digest.substring(PASSWORD_ID.length()) : dummyPassword)
                && recognized;
    }

    String newSessionToken() {
        var bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    String sessionDigest(String token) {
        return token != null && TOKEN.matcher(token).matches()
                ? HexFormat.of().formatHex(digest(token)) : null;
    }

    byte[] browserDigest(String cookie) {
        return cookie == null ? null : digest(cookie);
    }

    public String newCode() {
        return String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
    }

    byte[] codeDigest(UUID challenge, String code) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(codeKey);
            return mac.doFinal((challenge + ":" + code).getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not hash verification code");
        }
    }

    static boolean sameDigest(byte[] first, byte[] second) {
        return first != null && second != null && MessageDigest.isEqual(first, second);
    }

    private static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static IllegalArgumentException invalidKey() {
        return new IllegalArgumentException("mineberries.auth.otp-key must be base64 with at least 32 decoded bytes");
    }
}
