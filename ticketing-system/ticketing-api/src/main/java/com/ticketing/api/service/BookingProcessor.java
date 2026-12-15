package com.ticketing.api.service;

import com.ticketing.api.dto.BookingEvent;
import com.ticketing.domain.booking.Booking;
import com.ticketing.domain.booking.BookingInbox;
import com.ticketing.domain.booking.BookingStatus;
import com.ticketing.domain.booking.repository.BookingRepository;
import com.ticketing.domain.event.repository.SeatGradeRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.ticketing.domain.booking.BookingStatus.*;

@Service
@RequiredArgsConstructor
public class BookingProcessor {
    private final BookingRepository bookings;
    private final SeatGradeRepository grades;
    private final EntityManager entityManager;

    private Booking checkedBooking(BookingEvent event) {
        var booking = bookings.lockById(event.bookingId()).orElseThrow();
        if (!booking.getUserId().equals(event.userId()) || !booking.getEventId().equals(event.eventId())
                || !booking.getSeatGrade().getId().equals(event.gradeId())) {
            throw new IllegalArgumentException("Booking payload mismatch");
        }
        return booking;
    }

    @Transactional
    public void process(BookingEvent event) {
        apply(event, PENDING);
    }

    // Explicit operator recovery. Ordinary re-delivery never reopens a FAILED booking.
    @Transactional
    public void recoverFailed(BookingEvent event) {
        apply(event, FAILED);
    }

    private void apply(BookingEvent event, BookingStatus expected) {
        var booking = checkedBooking(event);
        var existing = entityManager.find(BookingInbox.class, event.deliveryId());
        if (existing != null) {
            if (!existing.getBookingId().equals(event.bookingId())) {
                throw new IllegalArgumentException("Reused message ID");
            }
            return;
        }
        if (booking.getStatus() != expected) return;
        entityManager.persist(new BookingInbox(event.deliveryId(), event.bookingId()));
        entityManager.flush();
        var status = grades.decreaseRemainCount(event.gradeId()) == 1 ? CONFIRMED : CANCELLED;
        if (bookings.transition(event.bookingId(), expected, status) != 1) {
            throw new IllegalStateException("Booking changed during processing");
        }
    }

    @Transactional
    public void fail(BookingEvent event) {
        checkedBooking(event);
        bookings.transition(event.bookingId(), PENDING, FAILED);
    }
}
