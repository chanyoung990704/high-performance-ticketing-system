package com.ticketing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.consumer.BookingCreatedConsumer;
import com.ticketing.api.dto.BookingEvent;
import com.ticketing.domain.outbox.*;
import com.ticketing.infra.outbox.OutboxRelay;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import java.util.concurrent.CompletableFuture;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@EnabledIfEnvironmentVariable(named="DAY2_RUN", matches="true")
@SpringBootTest(properties={"spring.kafka.listener.auto-startup=false","spring.jpa.show-sql=false",
        "ticket.queue.automatic=false","ticket.outbox.automatic=false"})
class DayTwoRegressionTest {
    @Autowired JdbcTemplate db;
    @Autowired BookingCreatedConsumer consumer;
    @Autowired ObjectMapper json;
    @Autowired OutboxRepository events;
    @Autowired OutboxRelay relay;
    @MockBean KafkaTemplate<String,Object> kafka;

    @Test
    void deliveryBoundaries() throws Exception {
        assertThat(db.queryForObject("SELECT DATABASE()",String.class)).startsWith("day2_");
        db.update("INSERT INTO event(id,title,event_date,status) VALUES (1,'demo',NOW(),'OPEN')");
        db.update("INSERT INTO users(id,email,name) VALUES (1,'a@example.com','A')");
        db.update("INSERT INTO seat_grade VALUES (1,1,'VIP',100,3,3)");
        db.update("INSERT INTO booking(id,user_id,event_id,seat_grade_id,status,price) VALUES(1001,1,1,1,'PENDING',100)");
        String payload = json.writeValueAsString(BookingEvent.of(1001L,1L,1L,1L));
        when(kafka.send(eq("booking-created"),anyString(),eq(payload)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker failure")));
        var row = events.save(new OutboxEvent("BOOKING",1001L,payload));
        var other = events.save(new OutboxEvent("BOOKING",1002L,"{}"));
        when(kafka.send("booking-created","1002","{}")).thenReturn(CompletableFuture.completedFuture(null));
        relay.relayEvents();
        await().until(() -> events.findById(row.getId()).orElseThrow().getStatus() == OutboxStatus.FAIL);
        assertThat(events.findById(other.getId()).orElseThrow().getStatus()).isEqualTo(OutboxStatus.SENT);
        var status = events.findById(row.getId()).orElseThrow().getStatus();
        assertThatThrownBy(() -> consumer.consume(payload, () -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(db.queryForObject("SELECT status FROM booking WHERE id=1001", String.class))
                    .isEqualTo("CONFIRMED");
            throw new IllegalStateException("ACK lost");
        })).hasMessage("ACK lost");
        consumer.consume(payload, () -> {});
        int left = db.queryForObject("SELECT remain_count FROM seat_grade WHERE id=1",Integer.class);
        System.out.println("DAY2 failed_send="+status+" initial=3 deliveries=2 remaining="+left);
        assertThat(status).isEqualTo(OutboxStatus.FAIL);
        assertThat(left).isEqualTo(2);
        var delayed = new CompletableFuture<org.springframework.kafka.support.SendResult<String,Object>>();
        when(kafka.send(eq("booking-created"),anyString(),eq(payload))).thenReturn(delayed);
        db.update("UPDATE outbox_event SET next_attempt_at=NULL WHERE id=?", row.getId());
        relay.relayEvents();
        relay.relayEvents();
        verify(kafka, times(2)).send(eq("booking-created"),anyString(),eq(payload));
        assertThat(events.findById(row.getId()).orElseThrow().getStatus()).isEqualTo(OutboxStatus.FAIL);
        verify(kafka,times(1)).send("booking-created","1002","{}");
        delayed.complete(null);
        await().until(() -> events.findById(row.getId()).orElseThrow().getStatus() == OutboxStatus.SENT);
        assertThat(events.findById(row.getId()).orElseThrow().getStatus()).isEqualTo(OutboxStatus.SENT);
    }
}
