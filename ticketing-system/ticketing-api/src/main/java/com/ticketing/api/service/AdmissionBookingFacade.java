package com.ticketing.api.service;

import com.ticketing.api.dto.BookingResponse;
import com.ticketing.api.exception.NotAdmittedException;
import com.ticketing.infra.redis.QueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class AdmissionBookingFacade {
    private final QueueService queue;
    private final SynchronousBookingService bookings;

    // Only the delegated call opens a database transaction.
    public BookingResponse reserve(Long eventId, Long gradeId, Long userId) {
        if (!queue.consumeAdmission(eventId, userId)) {
            throw new NotAdmittedException("입장 권한이 없거나 만료되었습니다.");
        }
        return bookings.reserve(eventId, gradeId, userId);
    }
}
