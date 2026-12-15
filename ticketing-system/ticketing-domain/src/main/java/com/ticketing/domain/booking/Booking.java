package com.ticketing.domain.booking;

import com.ticketing.domain.event.SeatGrade;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Entity
@Table(name = "booking")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@EntityListeners(AuditingEntityListener.class)
public class Booking {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private Long eventId;

    @Column(length = 64)
    private String requestKey;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "seat_grade_id", nullable = false)
    private SeatGrade seatGrade;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingStatus status;

    @Column(nullable = false)
    private int price;

    @CreatedDate
    @Column(updatable = false)
    private LocalDateTime bookedAt;

    public Booking(Long userId, SeatGrade seatGrade, BookingStatus status, int price) {
        this(userId, seatGrade, status, price, null);
    }

    public Booking(Long userId, SeatGrade seatGrade, BookingStatus status, int price, String requestKey) {
        this.requestKey = requestKey;
        this.userId = userId;
        this.seatGrade = seatGrade;
        this.eventId = seatGrade.getEvent().getId();
        this.status = status;
        this.price = price;
    }
}
