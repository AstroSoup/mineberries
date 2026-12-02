package ru.astrosoup.mineberries.auth.model;

import java.util.UUID;

/** Non-secret session identifier after cookie authentication. */
public record SessionIdentity(UUID sessionId, long userId) {}
