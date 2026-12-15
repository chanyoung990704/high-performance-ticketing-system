package com.ticketing.infra.outbox;

import com.ticketing.domain.outbox.OutboxEvent;
import com.ticketing.domain.outbox.OutboxRepository;
import com.ticketing.domain.outbox.OutboxStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "ticket.outbox.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class OutboxRelay {
    private final OutboxRepository events;
    private final KafkaTemplate<String, Object> kafka;
    private final TransactionTemplate tx;

    @Value("${ticket.outbox.automatic:true}")
    private boolean automatic;

    @Scheduled(fixedDelay = 500)
    public void tick() {
        if (automatic) relayEvents();
    }

    public void relayEvents() {
        var batch = tx.execute(status -> {
            var now = LocalDateTime.now();
            var rows = events.pending(now, PageRequest.of(0, 100));
            rows.forEach(row -> row.claim(now));
            return rows;
        });
        if (batch.isEmpty()) return;
        Map<Long, Delivery> deliveries = new HashMap<>();
        RuntimeException unavailable = null;
        for (var row : batch) {
            CompletableFuture<?> result;
            if (unavailable != null) {
                // Do not wait for broker metadata once per remaining row during an outage.
                result = CompletableFuture.failedFuture(unavailable);
            } else {
                try {
                    result = kafka.send("booking-created", row.getAggregateId().toString(), row.getPayload())
                            .orTimeout(30, TimeUnit.SECONDS);
                } catch (RuntimeException failure) {
                    unavailable = failure;
                    result = CompletableFuture.failedFuture(failure);
                }
            }
            deliveries.put(row.getId(), new Delivery(row.getAttempts(), result));
        }

        // Do not execute database work on the Kafka producer I/O thread.
        var futures = deliveries.values().stream().map(Delivery::result).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(futures).whenCompleteAsync((ignored, error) -> {
            if (error != null) log.warn("Outbox batch contains failed sends", error);
            try {
                tx.executeWithoutResult(status -> {
                    for (OutboxEvent row : events.lockBatch(deliveries.keySet())) {
                        var delivery = deliveries.get(row.getId());
                        if (row.getAttempts() == delivery.attempt() && row.getStatus() != OutboxStatus.SENT) {
                            row.complete(!delivery.result().isCompletedExceptionally());
                        }
                    }
                });
            } catch (RuntimeException failure) {
                log.error("Outbox completion failed, retry after lease expiry", failure);
            }
        });
    }

    private record Delivery(int attempt, CompletableFuture<?> result) {}
}
