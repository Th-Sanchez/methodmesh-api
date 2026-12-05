package com.events;

public record OrderPlacedEvent(String orderId, int amountCents) {
}
