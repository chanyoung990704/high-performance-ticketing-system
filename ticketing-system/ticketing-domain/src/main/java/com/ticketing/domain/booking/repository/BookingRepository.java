package com.ticketing.domain.booking.repository;

import com.ticketing.domain.booking.Booking;
import com.ticketing.domain.booking.BookingStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, Long> {
    Optional<Booking> findByUserIdAndRequestKey(Long userId, String requestKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from Booking b where b.id = :id")
    Optional<Booking> lockById(@Param("id") Long id);

    @Modifying
    @Query("update Booking b set b.status = :status where b.id = :id and b.status = :expected")
    int transition(@Param("id") Long id, @Param("expected") BookingStatus expected,
                   @Param("status") BookingStatus status);
}
