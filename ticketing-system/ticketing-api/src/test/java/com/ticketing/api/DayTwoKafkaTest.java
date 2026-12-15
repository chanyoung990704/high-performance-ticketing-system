package com.ticketing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.dto.BookingEvent;
import com.ticketing.api.dto.BookingRequest;
import com.ticketing.api.service.BookingProcessor;
import com.ticketing.api.service.BookingService;
import com.ticketing.infra.outbox.OutboxRelay;
import com.ticketing.infra.redis.QueueService;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named="DAY2_RUN",matches="true")
@SpringBootTest(properties={"spring.jpa.show-sql=false","ticket.queue.automatic=false",
        "ticket.outbox.automatic=false","spring.kafka.producer.properties.max.block.ms=3000",
        "spring.kafka.consumer.fetch-min-size=1"})
@EmbeddedKafka(kraft=true, partitions=9, topics={"booking-created","booking-created.DLQ"},
        bootstrapServersProperty="spring.kafka.bootstrap-servers")
class DayTwoKafkaTest {
    @Autowired JdbcTemplate db;
    @Autowired QueueService queue;
    @Autowired BookingService bookings;
    @Autowired BookingProcessor processor;
    @Autowired ObjectMapper mapper;
    @Autowired OutboxRelay relay;
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired KafkaTemplate<String,Object> kafka;

    private String status(long id) {
        return db.queryForObject("SELECT status FROM booking WHERE id=?",String.class,id);
    }

    private int stock() {
        return db.queryForObject("SELECT remain_count FROM seat_grade WHERE id=2",Integer.class);
    }

    private long accept(long user) {
        queue.enterQueue(2L,user);
        queue.processQueue(2L,1);
        return bookings.createBooking(user,new BookingRequest(user,2L,2L),"request-"+user).getBookingId();
    }

    @Test
    void outageReplayAndDlq() throws Exception {
        assertThat(db.queryForObject("SELECT DATABASE()",String.class)).startsWith("day2_");
        db.update("INSERT INTO event(id,title,event_date,status) VALUES(2,'Kafka',NOW(),'OPEN')");
        db.update("INSERT INTO seat_grade VALUES(2,2,'VIP',100,2,2)");
        db.update("INSERT INTO users(id,email,name) VALUES(2,'b@test.com','B'),(3,'c@test.com','C'),(4,'d@test.com','D')");
        db.execute("CREATE TRIGGER reject_outbox BEFORE INSERT ON outbox_event FOR EACH ROW " +
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected outbox failure'");
        try {
            assertThatThrownBy(() -> accept(2L)).hasStackTraceContaining("injected outbox failure");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM booking WHERE event_id=2",Integer.class)).isZero();
        } finally {
            db.execute("DROP TRIGGER reject_outbox");
        }
        long id = accept(2L);
        assertThat(accept(2L)).isEqualTo(id);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?",Integer.class,id)).isOne();
        String payload = db.queryForObject("SELECT payload FROM outbox_event WHERE aggregate_id=?",String.class,id);
        String key = Long.toString(id);

        // Isolate only the producer, keeping the consumer group and broker alive.
        var factory = (DefaultKafkaProducerFactory<?,?>) kafka.getProducerFactory();
        factory.updateConfigs(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,"127.0.0.1:1"));
        factory.reset();
        try {
            relay.relayEvents();
            await().untilAsserted(() -> assertThat(db.queryForObject("SELECT status FROM outbox_event WHERE aggregate_id=?",String.class,id)).isEqualTo("FAIL"));
            assertThat(status(id)).isEqualTo("PENDING");
            assertThat(stock()).isEqualTo(2);
        } finally {
            factory.updateConfigs(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()));
            factory.reset();
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            relay.relayEvents();
            assertThat(status(id)).isEqualTo("CONFIRMED");
            assertThat(db.queryForObject("SELECT status FROM outbox_event WHERE aggregate_id=?",String.class,id)).isEqualTo("SENT");
        });
        // Simulate the DB not retaining SENT after a successful broker write.
        db.update("UPDATE outbox_event SET status='INIT',next_attempt_at=NOW() WHERE aggregate_id=?",id);
        relay.relayEvents();
        var duplicates = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
        for (int n=0; n<100; n++) duplicates.add(kafka.send("booking-created",key,payload));
        java.util.concurrent.CompletableFuture.allOf(duplicates.toArray(java.util.concurrent.CompletableFuture[]::new))
                .get(15, TimeUnit.SECONDS);
        var last = kafka.send("booking-created",key,mapper.writeValueAsString(
                BookingEvent.of(id,2L,2L,2L))).get(15,TimeUnit.SECONDS).getRecordMetadata();
        var partition = new TopicPartition(last.topic(),last.partition());
        try (var admin = Admin.create(Map.of("bootstrap.servers",broker.getBrokersAsString()))) {
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                var offset = admin.listConsumerGroupOffsets("booking-processor").partitionsToOffsetAndMetadata()
                        .get(5,TimeUnit.SECONDS).get(partition);
                return offset != null && offset.offset() > last.offset();
            });
        }
        assertThat(stock()).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM booking_inbox WHERE booking_id=?",Integer.class,id)).isOne();

        long failed = accept(3L);
        long sold = accept(4L);
        // Reject the final status write, after Inbox insertion and inventory decrement.
        db.execute("CREATE TRIGGER fail_confirmation BEFORE UPDATE ON booking FOR EACH ROW " +
                "BEGIN IF NEW.id="+failed+" AND NEW.status='CONFIRMED' THEN SIGNAL SQLSTATE '45000' " +
                "SET MESSAGE_TEXT='injected failure'; END IF; END");
        String retry = db.queryForObject("SELECT payload FROM outbox_event WHERE aggregate_id=?",String.class,failed);
        kafka.send("booking-created",Long.toString(failed),retry).get(10,TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(30)).until(() -> "FAILED".equals(status(failed)));
        assertThat(stock()).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM booking_inbox WHERE booking_id=?",Integer.class,failed)).isZero();
        db.execute("DROP TRIGGER fail_confirmation");
        var event = mapper.readValue(retry,BookingEvent.class);
        processor.recoverFailed(event);
        processor.recoverFailed(event);
        processor.fail(event);
        assertThat(status(failed)).isEqualTo("CONFIRMED");
        relay.relayEvents();
        await().atMost(Duration.ofSeconds(20)).until(() -> "CANCELLED".equals(status(sold)));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id IN (?,?,?) AND status='SENT'",
                        Integer.class,id,failed,sold)).isEqualTo(3));
        assertThat(stock()).isZero();
        assertThat(status(id)).isEqualTo("CONFIRMED");
        System.out.println("DAY2 Kafka replay=100 inbox=1 rollback=verified recovery=CONFIRMED sold=CANCELLED remaining=0");
    }
}
