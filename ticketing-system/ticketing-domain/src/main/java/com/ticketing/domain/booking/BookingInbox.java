package com.ticketing.domain.booking;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.LocalDateTime;

// This table belongs exclusively to the booking-processor consumer group.
@Entity
@Table(name = "booking_inbox")
@Getter
@NoArgsConstructor
public class BookingInbox {
    @Id
    @Column(length = 64)
    private String messageId;
    private Long bookingId;
    private LocalDateTime processedAt;

    public BookingInbox(String messageId, Long bookingId) {
        this.messageId = messageId;
        this.bookingId = bookingId;
        this.processedAt = LocalDateTime.now();
    }
}
