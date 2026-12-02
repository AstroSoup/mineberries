package ru.astrosoup.mineberries.auth.model;

/**
 * A normalized account picture ready for storage or download.
 *
 * @param contentType image media type
 * @param content encoded image bytes
 */
public record Avatar(String contentType, byte[] content) {}
