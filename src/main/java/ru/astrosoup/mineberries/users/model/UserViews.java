package ru.astrosoup.mineberries.users.model;

import java.time.Instant;
import java.util.List;

/** Account, role and inbox responses without credential or session data. */
public final class UserViews {
    private UserViews() {}

    /** Public fields used by own-profile and authorized administrative reads. */
    public record Profile(long userId, String nickname, String status, boolean hasPicture) {
        public boolean active() { return "ACTIVE".equals(status); }
    }

    /** Minimal result of an authorized, exact buyer lookup for an offer. */
    public record Buyer(long userId, String nickname) {}

    /** A role and its currently granted permission codes. */
    public record Role(long roleId, String name, String description, List<String> permissions) {}

    /** One entry in a player's own notification inbox. */
    public record Notification(long notificationId, String type, String text, boolean read, Instant createdAt) {}
}
