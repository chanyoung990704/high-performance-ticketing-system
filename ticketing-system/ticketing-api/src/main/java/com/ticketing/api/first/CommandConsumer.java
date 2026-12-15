package com.ticketing.api.first;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.domain.booking.Booking;
import com.ticketing.domain.booking.BookingInbox;
import com.ticketing.domain.booking.BookingStatus;
import com.ticketing.domain.booking.repository.BookingRepository;
import com.ticketing.domain.event.repository.SeatGradeRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name="ticket.kafka-first.enabled", havingValue="true")
@RequiredArgsConstructor
public class CommandConsumer {
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final JdbcTemplate db;
    private final BookingRepository bookings;
    private final SeatGradeRepository grades;
    private final EntityManager em;

    @KafkaListener(topics="reservation-command", groupId="command-processor", concurrency="3")
    public void consume(String payload, Acknowledgment ack) throws Exception {
        var cmd = mapper.readValue(payload,ReservationCommand.class);
        tx.executeWithoutResult(status -> apply(cmd));
        ack.acknowledge();
    }

    private void apply(ReservationCommand cmd) {
        // First delivery wins. Serialize competing commands for one user before reading state.
        var users = db.queryForList("SELECT id FROM users WHERE id=? FOR UPDATE",Long.class,cmd.userId());
        if (db.queryForObject("SELECT COUNT(*) FROM command_receipt WHERE request_id=?",
                Integer.class,cmd.requestId().toString()) != 0) return;
        var grade = grades.findById(cmd.gradeId()).filter(g -> g.getEvent().getId() == cmd.eventId());
        if (users.isEmpty() || grade.isEmpty() || db.queryForObject(
                "SELECT COUNT(*) FROM booking WHERE user_id=? AND active_event_id=?",
                Integer.class,cmd.userId(),cmd.eventId()) > 0) {
            record(cmd,"REJECTED",null);
            return;
        }
        var outcome = grades.decreaseRemainCount(cmd.gradeId()) == 1
                ? BookingStatus.CONFIRMED : BookingStatus.CANCELLED;
        var booking = bookings.save(new Booking(cmd.userId(),grade.get(),outcome,grade.get().getPrice()));
        em.persist(new BookingInbox("cmd-" + cmd.requestId(),booking.getId()));
        record(cmd,outcome.name(),booking.getId());
    }

    private void record(ReservationCommand cmd, String status, Long bookingId) {
        db.update("INSERT INTO command_receipt(request_id,user_id,event_id,grade_id,status,booking_id) VALUES(?,?,?,?,?,?)",
                cmd.requestId().toString(),cmd.userId(),cmd.eventId(),cmd.gradeId(),status,bookingId);
    }

    @KafkaListener(topics="reservation-command.DLQ", groupId="command-dlq")
    public void failed(String payload, Acknowledgment ack) throws Exception {
        var cmd = mapper.readValue(payload,ReservationCommand.class);
        db.update("INSERT INTO command_receipt(request_id,user_id,event_id,grade_id,status) VALUES(?,?,?,?,'FAILED') " +
                        "ON DUPLICATE KEY UPDATE request_id=request_id",
                cmd.requestId().toString(),cmd.userId(),cmd.eventId(),cmd.gradeId());
        ack.acknowledge();
    }
}
