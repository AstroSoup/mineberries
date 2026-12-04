package ru.astrosoup.mineberries.bots.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Credential;
import ru.astrosoup.mineberries.support.web.ApiProblem;

/** Encrypts game credentials before they reach any durable task, outbox, projection, or audit. */
@Component
class CourierCredentials {
    private final RSAPublicKey recipient;
    private final String keyId;

    CourierCredentials(@Value("${mineberries.courier.credential-public-key:}") String key,
                       @Value("${mineberries.courier.credential-key-id:}") String keyId) {
        if (key.isBlank() && keyId.isBlank()) {
            recipient = null;
        } else {
            try {
                var parsed = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(key.strip())));
                if (!(parsed instanceof RSAPublicKey rsa) || rsa.getModulus().bitLength() < 2048
                        || rsa.getModulus().bitLength() > 8192 || !keyId.matches("[a-zA-Z0-9_.-]{1,64}")) {
                    throw new IllegalArgumentException();
                }
                recipient = rsa;
            } catch (GeneralSecurityException | IllegalArgumentException invalid) {
                throw new IllegalStateException("Invalid courier recipient-key configuration");
            }
        }
        this.keyId = keyId;
    }

    Credential encrypt(UUID command, String value) {
        ApiProblem.text(value, 128);
        if (recipient == null) throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "courier_recipient_key_not_configured");
        byte[] password = value.getBytes(StandardCharsets.UTF_8);
        try {
            if (password.length > 128) throw ApiProblem.invalid();
            var cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
            cipher.init(Cipher.ENCRYPT_MODE, recipient, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                    new PSource.PSpecified(command.toString().getBytes(StandardCharsets.US_ASCII))));
            return new Credential(keyId, Base64.getEncoder().encodeToString(cipher.doFinal(password)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Courier credential encryption failed");
        } finally {
            Arrays.fill(password, (byte) 0);
        }
    }
}
