package com.ticketing.domain.outbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.*;

public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OutboxEvent o where o.status <> com.ticketing.domain.outbox.OutboxStatus.SENT " +
           "and (o.nextAttemptAt is null or o.nextAttemptAt <= :now) order by o.id")
    List<OutboxEvent> pending(@Param("now") LocalDateTime now, Pageable page);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OutboxEvent o where o.id in :ids order by o.id")
    List<OutboxEvent> lockBatch(@Param("ids") Collection<Long> ids);
}
