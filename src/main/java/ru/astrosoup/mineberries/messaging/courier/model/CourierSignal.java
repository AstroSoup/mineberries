package ru.astrosoup.mineberries.messaging.courier.model;

import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;

/** Courier registry and telemetry payload types shared by the courier wire contracts. */
public final class CourierSignal {
    private CourierSignal() {}

    /** A's two supported courier configuration operations. */
    public enum Action { REGISTER, DRAIN }

    /** B's observation of live availability, independent of A's configured state. */
    public enum Live { READY, BUSY, OFFLINE }

    /** Credential envelope encrypted for the configured recipient, including its key ID. */
    public record Credential(String keyId, String ciphertext) {
        public Credential {
            if (keyId == null || !keyId.matches("[a-zA-Z0-9_.-]{1,64}") || ciphertext == null
                    || ciphertext.isBlank() || ciphertext.length() > 2048) {
                throw new IllegalArgumentException("Invalid courier credential envelope");
            }
        }
        @Override public String toString() { return "CourierCredential[redacted]"; }
    }

    /** A bounded observation of a courier's location, not a block/container position. */
    public record Position(String world, double x, double y, double z) {
        public Position {
            if (world == null || world.isBlank() || world.length() > 50 || world.indexOf('|') >= 0
                    || world.indexOf('\0') >= 0 || !bounded(x, 30_000_000) || !bounded(y, 2048) || !bounded(z, 30_000_000)) {
                throw new IllegalArgumentException("Invalid courier position");
            }
        }
        private static boolean bounded(double n, double limit) { return Double.isFinite(n) && Math.abs(n) <= limit; }
    }

    /** One entry in a live sample; a missing position is never evidence of movement. */
    public record Sample(String nickname, Live state, Position position) {
        public Sample {
            DomainPreconditions.nickname(nickname, "courier");
            DomainPreconditions.nonNull(state, "state");
        }
    }
}
