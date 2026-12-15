package com.ticketing.api.dto;

import java.util.UUID;

public record BookingEvent(Long bookingId, Long userId, Long eventId, Long gradeId, UUID messageId) {
    public static BookingEvent of(Long bookingId, Long userId, Long eventId, Long gradeId) {
        return new BookingEvent(bookingId, userId, eventId, gradeId, UUID.randomUUID());
    }

    public String deliveryId() {
        // Payloads stored before V9 have no UUID. Keep their identity stable on replay.
        return messageId == null ? "legacy-" + bookingId : messageId.toString();
    }
}
