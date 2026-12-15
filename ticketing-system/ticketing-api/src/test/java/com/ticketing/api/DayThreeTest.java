package com.ticketing.api;

import com.ticketing.api.dto.BookingRequest;
import com.ticketing.api.dto.BookingResponse;
import com.ticketing.api.first.KafkaFirstController;
import com.ticketing.api.service.AdmissionBookingFacade;
import com.ticketing.api.service.SynchronousBookingService;
import com.ticketing.infra.outbox.OutboxRelay;
import com.ticketing.infra.redis.QueueService;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.web.bind.annotation.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Import(DayThreeTest.Endpoints.class)
@EnabledIfEnvironmentVariable(named="DAY3_RUN", matches="true")
@EmbeddedKafka(kraft=true, partitions=9, topics={"booking-created","booking-created.DLQ",
        "reservation-command","reservation-command.DLQ"}, bootstrapServersProperty="spring.kafka.bootstrap-servers")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","spring.threads.virtual.enabled=false","ticket.day3=true",
        "spring.datasource.hikari.maximum-pool-size=10","spring.jpa.show-sql=false",
        "ticket.queue.automatic=false","ticket.queue.per-second=200","ticket.queue.max-active=20",
        "ticket.kafka-first.enabled=true","ticket.outbox.automatic=false","spring.kafka.consumer.fetch-min-size=1"})
class DayThreeTest {
    @RestController
    @ConditionalOnProperty(name="ticket.day3")
    static class Endpoints {
        @Autowired QueueService queue;
        @Autowired SynchronousBookingService direct;
        @Autowired AdmissionBookingFacade gated;

        @PostMapping("/bench/admit/{event}/{user}")
        CompletableFuture<Void> admit(@PathVariable("event") long event, @PathVariable("user") long user) {
            // Waiting clients must not occupy every Tomcat worker needed to redeem grants.
            queue.enterQueue(event,user);
            return CompletableFuture.runAsync(() -> waitForGrant(event,user),Thread::startVirtualThread);
        }

        private void waitForGrant(long event, long user) {
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            while (!queue.isAdmitted(event,user)) {
                if (System.nanoTime()>deadline) throw new IllegalStateException("admission timeout");
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
        }

        @PostMapping("/bench/{mode}")
        BookingResponse book(@RequestParam("userId") long user, @RequestBody BookingRequest request,
                             @PathVariable("mode") String mode) {
            return mode.equals("direct") ? direct.reserve(request.getEventId(),request.getGradeId(),user)
                    : gated.reserve(request.getEventId(),request.getGradeId(),user);
        }
    }

    @LocalServerPort int port;
    @Autowired QueueService queue;
    @Autowired JdbcTemplate db;
    @Autowired OutboxRelay relay;
    @Autowired HikariDataSource pool;
    @Autowired MeterRegistry metrics;
    @Autowired KafkaFirstController commands;
    private final Path dir = Path.of(System.getenv("DAY3_DIR"));
    private int event;

    void seed(int id,int stock) {
        db.update("INSERT INTO event(id,title,event_date,status) VALUES (?,'Compare',NOW(),'OPEN')",id);
        db.update("INSERT INTO seat_grade VALUES (?,?,'VIP',100,?,?)",id,id,stock,stock);
    }

    @Test
    void compare() throws Exception {
        assertThat(db.queryForObject("SELECT DATABASE()",String.class)).startsWith("day3_");
        db.update("""
                INSERT INTO users(id,email,name) WITH RECURSIVE u(n) AS
                (SELECT 1 UNION ALL SELECT n+1 FROM u WHERE n<500)
                SELECT n,CONCAT(n,'@example.org'),'test' FROM u
                """);
        Files.writeString(dir.resolve("runs.csv"),"event,round,version,count,stock,confirmed,cancelled,sold,acquires,meanAcquireMs,peakPending,timeouts\n");
        for (int v=1; v<=4; v++) run(0,v,100,100);
        for (int round=1; round<=3; round++) {
            for (int stock : new int[]{400,30}) {
                for (int i=0; i<4; i++) run(round,1+(i+round-1)%4,stock==400 ? 400 : 100,stock);
            }
        }
        replay();
    }

    void replay() {
        seed(99,2);
        var key = UUID.randomUUID();
        var req = new BookingRequest(1L,99L,99L);
        queue.enterQueue(99L,1L);
        queue.processQueue(99L,1);
        var receipt = commands.submit(1L,req,key).getBody();
        await().until(() -> commands.lookup(receipt.requestId(),1L).status().equals("CONFIRMED"));
        queue.enterQueue(99L,1L);
        queue.processQueue(99L,1);
        assertThat(commands.submit(1L,req,key).getBody().requestId()).isEqualTo(receipt.requestId());
        queue.enterQueue(99L,1L);
        queue.processQueue(99L,1);
        var duplicate = commands.submit(1L,req,UUID.randomUUID()).getBody();
        await().until(() -> commands.lookup(duplicate.requestId(),1L).status().equals("REJECTED"));
        assertThat(db.queryForObject("SELECT remain_count FROM seat_grade WHERE id=99",Integer.class)).isOne();
    }

    void run(int round,int version,int count,int stock) throws Exception {
        int id = ++event;
        seed(id,stock);
        var acquire = metrics.get("hikaricp.connections.acquire").timer();
        var timeouts = metrics.get("hikaricp.connections.timeout").counter();
        long before = acquire.count();
        double wait = acquire.totalTime(TimeUnit.MILLISECONDS);
        double failures = timeouts.count();
        var pending = new AtomicInteger();
        Path file = dir.resolve(id+".csv");
        var terminal = new HashMap<Integer,Long>();
        int sold = 0;
        // Observe committed state through an independent connection, outside the measured pool.
        try (var observer = DriverManager.getConnection(pool.getJdbcUrl(),pool.getUsername(),pool.getPassword());
             var query = observer.prepareStatement("SELECT user_id FROM booking WHERE event_id=? AND status IN ('CONFIRMED','CANCELLED')");
             var scheduler = Executors.newScheduledThreadPool(3)) {
            query.setInt(1,id);
            scheduler.scheduleAtFixedRate(() -> pending.accumulateAndGet(
                    pool.getHikariPoolMXBean().getThreadsAwaitingConnection(), Math::max),0,10,TimeUnit.MILLISECONDS);
            if (version>1) scheduler.scheduleWithFixedDelay(() -> queue.processQueue((long)id,20),0,100,TimeUnit.MILLISECONDS);
            if (version==3) scheduler.scheduleWithFixedDelay(relay::relayEvents,500,500,TimeUnit.MILLISECONDS);
            var client = new ProcessBuilder("python3",System.getenv("DAY3_CLIENT"),""+port,""+version,
                    ""+id,""+count,file.toString()).redirectErrorStream(true).redirectOutput(dir.resolve(id+".log").toFile()).start();
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(90);
            boolean done = false;
            while (!done || terminal.size()+sold<count) {
                if (System.nanoTime()>deadline) throw new TimeoutException("event "+id);
                if (!done && !client.isAlive()) {
                    assertThat(client.exitValue()).as("event %s",id).isZero();
                    for (String line : Files.readAllLines(file)) if (line.split(",")[4].equals("409")) sold++;
                    done = true;
                }
                try (var rs=query.executeQuery()) {
                    long seen = System.currentTimeMillis();
                    while (rs.next()) terminal.putIfAbsent(rs.getInt(1),seen);
                }
                Thread.sleep(25);
            }
        }
        if (version==3) await().until(() -> db.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT'", Integer.class)==0);
        var samples = acquire.count()-before;
        double mean = (acquire.totalTime(TimeUnit.MILLISECONDS)-wait)/samples;
        int confirmed = db.queryForObject("SELECT COUNT(DISTINCT user_id) FROM booking WHERE event_id=? AND status='CONFIRMED'",Integer.class,id);
        int cancelled = db.queryForObject("SELECT COUNT(*) FROM booking WHERE event_id=? AND status='CANCELLED'",Integer.class,id);
        assertThat(confirmed).isEqualTo(stock);
        assertThat(confirmed+cancelled+sold).isEqualTo(count);
        assertThat(db.queryForObject("SELECT remain_count FROM seat_grade WHERE id=?",Integer.class,id)).isZero();
        if (version>=3) assertThat(db.queryForObject("SELECT COUNT(*) FROM booking_inbox i JOIN booking b ON i.booking_id=b.id WHERE b.event_id=?",Integer.class,id)).isEqualTo(count-sold);
        var rows = new ArrayList<String>();
        for (String line : Files.readAllLines(file)) {
            String[] fields = line.split(",");
            long end = fields[4].equals("409") ? Long.parseLong(fields[3]) : terminal.get(Integer.valueOf(fields[0]));
            rows.add(line+","+end);
        }
        Files.write(file,rows);
        Files.writeString(dir.resolve("runs.csv"),String.format(Locale.ROOT,"%d,%d,%d,%d,%d,%d,%d,%d,%d,%.3f,%d,%.0f%n",
                id,round,version,count,stock,confirmed,cancelled,sold,samples,mean,pending.get(),timeouts.count()-failures),StandardOpenOption.APPEND);
    }
}
