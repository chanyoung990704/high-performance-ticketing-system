package com.ticketing.api;

import com.ticketing.api.dto.BookingRequest;
import com.ticketing.api.exception.SoldOutException;
import com.ticketing.api.service.BookingService;
import com.ticketing.infra.redis.QueueService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named="DAY2_LOAD",matches="true")
@SpringBootTest(properties={"spring.jpa.show-sql=false","ticket.queue.automatic=false",
        "ticket.queue.per-second=10000","ticket.queue.max-active=10000",
        "spring.kafka.consumer.fetch-min-size=1","logging.level.org.apache.kafka=WARN"})
@EmbeddedKafka(kraft=true, partitions=9, topics={"booking-created","booking-created.DLQ"},
        bootstrapServersProperty="spring.kafka.bootstrap-servers")
class PerformanceLoadTest {
    @Autowired JdbcTemplate db;
    @Autowired QueueService queue;
    @Autowired BookingService service;

    private int count(String sql) {
        return db.queryForObject(sql,Integer.class);
    }

    @Test
    void reconcileAfterBurst() throws Exception {
        assertThat(db.queryForObject("SELECT DATABASE()",String.class)).startsWith("day2_");
        db.update("""
                INSERT INTO users(id,email,name)
                WITH RECURSIVE digits(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM digits WHERE n<99)
                SELECT 1+a.n*100+b.n, CONCAT(a.n,'-',b.n,'@example.org'),'load'
                FROM digits a CROSS JOIN digits b
                """);
        db.update("INSERT INTO event(id,title,event_date,status) VALUES(1,'Burst',NOW(),'OPEN')");
        db.update("INSERT INTO seat_grade VALUES(1,1,'VIP',100,500,500)");
        for (long user=1; user<=10000; user++) queue.enterQueue(1L,user);
        for (int i=0; i<100; i++) queue.processQueue(1L,100);

        var accepted = new AtomicInteger();
        var rejected = new AtomicInteger();
        var tasks = new ArrayList<Future<?>>();
        try (var workers = Executors.newFixedThreadPool(100)) {
            for (long u=1; u<=10000; u++) {
                long user = u;
                tasks.add(workers.submit(() -> {
                    try {
                        service.createBooking(user,new BookingRequest(user,1L,1L),"r-"+user);
                        accepted.incrementAndGet();
                    } catch (SoldOutException expected) {
                        rejected.incrementAndGet();
                    }
                }));
            }
            for (var task : tasks) task.get(180,TimeUnit.SECONDS);
        }
        assertThat(accepted.get()+rejected.get()).isEqualTo(10000);
        await().pollInterval(Duration.ofSeconds(1)).atMost(Duration.ofMinutes(4)).untilAsserted(() -> {
            assertThat(count("SELECT COUNT(*) FROM outbox_event WHERE status='SENT'")).isEqualTo(accepted.get());
            assertThat(count("SELECT COUNT(*) FROM booking_inbox")).isEqualTo(accepted.get());
        });
        assertThat(count("SELECT COUNT(*) FROM booking")).isEqualTo(accepted.get());
        assertThat(count("SELECT COUNT(DISTINCT user_id) FROM booking")).isEqualTo(accepted.get());
        assertThat(count("SELECT COUNT(*) FROM booking WHERE status='CONFIRMED'")).isEqualTo(500);
        assertThat(count("SELECT remain_count FROM seat_grade WHERE id=1")).isZero();
        int cancelled = count("SELECT COUNT(*) FROM booking WHERE status='CANCELLED'");
        assertThat(cancelled).isEqualTo(accepted.get()-500);
        System.out.printf("DAY2 requests=10000 accepted=%d soldOut=%d confirmed=500 cancelled=%d remaining=0%n",
                accepted.get(),rejected.get(),cancelled);
    }
}
