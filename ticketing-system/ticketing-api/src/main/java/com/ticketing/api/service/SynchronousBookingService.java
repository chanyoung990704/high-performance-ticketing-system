package com.ticketing.api.service;

import com.ticketing.api.dto.BookingResponse;
import com.ticketing.api.exception.NotFoundException;
import com.ticketing.api.exception.SoldOutException;
import com.ticketing.domain.booking.Booking;
import com.ticketing.domain.booking.BookingStatus;
import com.ticketing.domain.booking.repository.BookingRepository;
import com.ticketing.domain.event.repository.SeatGradeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SynchronousBookingService {
    private final SeatGradeRepository grades;
    private final BookingRepository bookings;

    @Transactional
    public BookingResponse reserve(Long eventId, Long gradeId, Long userId) {
        var grade = grades.findById(gradeId)
                .filter(g -> eventId.equals(g.getEvent().getId()))
                .orElseThrow(() -> new NotFoundException("해당 공연의 좌석 등급이 없습니다."));
        if (grades.decreaseRemainCount(gradeId) != 1) {
            throw new SoldOutException("매진되었습니다.");
        }
        var booking = new Booking(userId, grade, BookingStatus.CONFIRMED, grade.getPrice());
        return BookingResponse.from(bookings.save(booking));
    }
}
