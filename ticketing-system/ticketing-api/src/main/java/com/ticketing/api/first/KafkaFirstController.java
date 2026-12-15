package com.ticketing.api.first;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.dto.BookingRequest;
import com.ticketing.api.exception.NotAdmittedException;
import com.ticketing.infra.redis.QueueService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/commands")
@ConditionalOnProperty(name="ticket.kafka-first.enabled", havingValue="true")
@RequiredArgsConstructor
public class KafkaFirstController {
    public record Receipt(UUID requestId, String status, Long bookingId) {}
    private final QueueService queue;
    private final ObjectMapper mapper;
    private final KafkaTemplate<String,Object> kafka;
    private final JdbcTemplate db;

    @PostMapping
    public ResponseEntity<Receipt> submit(@RequestParam long userId, @RequestBody BookingRequest request,
            @RequestHeader("Idempotency-Key") UUID key) {
        if (request.getEventId() == null || request.getGradeId() == null || userId <= 0)
            throw new IllegalArgumentException("예약 정보가 올바르지 않습니다.");
        if (!queue.consumeAdmission(request.getEventId(), userId))
            throw new NotAdmittedException("새 입장권이 필요합니다.");
        var id = UUID.nameUUIDFromBytes((userId + "/" + key).getBytes(StandardCharsets.UTF_8));
        var cmd = new ReservationCommand(id, userId, request.getEventId(), request.getGradeId());
        try {
            kafka.send("reservation-command",id.toString(),mapper.writeValueAsString(cmd))
                    .get(10, TimeUnit.SECONDS);
            return ResponseEntity.accepted().body(new Receipt(id,"ACCEPTED",null));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // A timeout can leave the write outcome unknown. Retry using the original key.
            return ResponseEntity.status(503).body(new Receipt(id,"UNKNOWN",null));
        }
    }

    @GetMapping("/{id}")
    public Receipt lookup(@PathVariable UUID id, @RequestParam long userId) {
        return db.query("SELECT status,booking_id FROM command_receipt WHERE request_id=? AND user_id=?",
                (rs,index) -> new Receipt(id,rs.getString(1),rs.getObject(2,Long.class)),id.toString(),userId)
                .stream().findFirst().orElse(new Receipt(id,"UNKNOWN",null));
    }
}
