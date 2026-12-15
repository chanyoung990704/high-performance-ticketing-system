package com.ticketing.api.controller;

import com.ticketing.api.dto.BookingRequest;
import com.ticketing.api.dto.BookingResponse;
import com.ticketing.api.service.BookingService;
import com.ticketing.domain.booking.Booking;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/bookings")
@RequiredArgsConstructor
public class BookingController {

    private final BookingService bookingService;

    @PostMapping
    @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
    public BookingResponse createBooking(@RequestParam Long userId, @RequestBody BookingRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return bookingService.createBooking(userId, request, key);
    }

    @GetMapping("/{bookingId}")
    public BookingResponse getBooking(@PathVariable Long bookingId) {
        Booking booking = bookingService.getBooking(bookingId);
        return BookingResponse.from(booking);
    }
}
