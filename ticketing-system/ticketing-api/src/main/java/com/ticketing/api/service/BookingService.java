package com.ticketing.api.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.dto.*;
import com.ticketing.api.exception.*;
import com.ticketing.domain.booking.Booking;
import com.ticketing.domain.booking.BookingStatus;
import com.ticketing.domain.booking.repository.BookingRepository;
import com.ticketing.domain.event.repository.SeatGradeRepository;
import com.ticketing.domain.outbox.OutboxEvent;
import com.ticketing.domain.outbox.OutboxRepository;
import com.ticketing.infra.redis.QueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class BookingService {
    private final QueueService queue;
    private final BookingRepository bookings;
    private final SeatGradeRepository grades;
    private final OutboxRepository outbox;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;

    public BookingResponse createBooking(Long userId, BookingRequest request, String key) {
        if (key != null && !key.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("잘못된 Idempotency-Key");
        }
        if (request.getEventId() == null || request.getGradeId() == null) {
            throw new IllegalArgumentException("공연과 좌석 등급이 필요합니다.");
        }
        if (!queue.consumeAdmission(request.getEventId(), userId)) {
            throw new NotAdmittedException("입장권이 만료되었거나 사용되었습니다.");
        }
        try {
            return tx.execute(status -> accept(userId, request, key));
        } catch (DataIntegrityViolationException e) {
            String cause = String.valueOf(e.getMostSpecificCause().getMessage());
            if (!cause.contains("uq_live_booking") && !cause.contains("uq_booking_request")) throw e;
            if (key != null) {
                var previous = bookings.findByUserIdAndRequestKey(userId, key);
                if (previous.isPresent()) return replay(previous.get(), request);
            }
            throw new DuplicateBookingException("이미 접수된 예약입니다.");
        }
    }

    private BookingResponse replay(Booking booking, BookingRequest request) {
        if (!booking.getEventId().equals(request.getEventId())
                || !booking.getSeatGrade().getId().equals(request.getGradeId())) {
            throw new DuplicateBookingException("같은 키로 다른 예약을 요청할 수 없습니다.");
        }
        return BookingResponse.from(booking);
    }

    private BookingResponse accept(Long userId, BookingRequest request, String key) {
        if (key != null) {
            var previous = bookings.findByUserIdAndRequestKey(userId, key);
            if (previous.isPresent()) return replay(previous.get(), request);
        }
        var grade = grades.findById(request.getGradeId())
                .filter(g -> request.getEventId().equals(g.getEvent().getId()))
                .orElseThrow(() -> new NotFoundException("해당 공연의 좌석 등급이 없습니다."));
        if (grade.getRemainCount() <= 0) throw new SoldOutException("매진되었습니다.");
        var booking = bookings.save(new Booking(userId, grade, BookingStatus.PENDING, grade.getPrice(), key));
        var event = BookingEvent.of(booking.getId(), userId, booking.getEventId(), grade.getId());
        try {
            outbox.save(new OutboxEvent("BOOKING", booking.getId(), mapper.writeValueAsString(event)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("이벤트 직렬화 실패", e);
        }
        return BookingResponse.pending(booking.getId());
    }

    public Booking getBooking(Long bookingId) {
        return bookings.findById(bookingId).orElseThrow(() -> new NotFoundException("예약 정보를 찾을 수 없습니다."));
    }
}
