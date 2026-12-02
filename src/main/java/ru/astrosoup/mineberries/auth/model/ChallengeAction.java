package ru.astrosoup.mineberries.auth.model;

/** Account actions that require an OTP, with the self-service permission each action needs. */
public enum ChallengeAction {
    REGISTER(null),
    CHANGE_NICKNAME("profile.edit_own"),
    CHANGE_PASSWORD("profile.edit_own"),
    DELETE_ACCOUNT("profile.delete_own");

    private final String permission;

    ChallengeAction(String permission) {
        this.permission = permission;
    }

    public String permission() {
        return permission;
    }
}
