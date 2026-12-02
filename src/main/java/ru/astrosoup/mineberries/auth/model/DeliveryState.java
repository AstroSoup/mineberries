package ru.astrosoup.mineberries.auth.model;

/** State of the banker dispatch, independent of whether the code can still be entered. */
public enum DeliveryState {
    PENDING, DELIVERED, FAILED, CANCELLED
}
