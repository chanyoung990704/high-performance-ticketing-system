package com.ticketing.domain.outbox;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.LocalDateTime;

@Entity
@Table(name = "outbox_event")
@Getter
@NoArgsConstructor
public class OutboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String aggregateType;

    @Column(nullable = false)
    private Long aggregateId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private OutboxStatus status;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public OutboxEvent(String aggregateType, Long aggregateId, String payload) {
        this.aggregateType = aggregateType;
        this.aggregateId = aggregateId;
        this.payload = payload;
        this.status = OutboxStatus.INIT;
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
    }

    private int attempts;
    private LocalDateTime nextAttemptAt;

    public void claim(LocalDateTime now) {
        attempts++;
        updatedAt = now;
        nextAttemptAt = now.plusMinutes(2);
    }

    public void complete(boolean sent) {
        status = sent ? OutboxStatus.SENT : OutboxStatus.FAIL;
        updatedAt = LocalDateTime.now();
        nextAttemptAt = sent ? null : updatedAt.plusSeconds(Math.min(60, 1L << Math.min(6, attempts - 1)));
    }
}
