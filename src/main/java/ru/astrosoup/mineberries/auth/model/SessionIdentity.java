package ru.astrosoup.mineberries.auth.model;

import java.util.UUID;

/**
 * Authenticated principal that identifies a session and account without carrying the bearer token.
 *
 * @param sessionId database identifier of the authenticated session
 * @param userId identifier of the account that owns the session
 */
public record SessionIdentity(UUID sessionId, long userId) {}
