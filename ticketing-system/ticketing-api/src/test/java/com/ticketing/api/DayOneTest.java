package com.ticketing.api;

import com.ticketing.api.exception.NotAdmittedException;
import com.ticketing.api.exception.SoldOutException;
import com.ticketing.api.service.AdmissionBookingFacade;
import com.ticketing.api.service.SynchronousBookingService;
import com.ticketing.infra.redis.QueueService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DAY1_RUN", matches = "true")
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false", "spring.jpa.show-sql=false",
        "spring.datasource.hikari.maximum-pool-size=10",
        "ticket.outbox.enabled=false", "ticket.queue.automatic=false", "ticket.queue.per-second=200",
        "ticket.queue.max-active=10"})
class DayOneTest {
    @Autowired JdbcTemplate db;
    @Autowired SynchronousBookingService direct;
    @Autowired AdmissionBookingFacade gated;
    @Autowired QueueService queue;
    @Autowired MeterRegistry metrics;

    private void seed(int id, int stock) {
        db.update("INSERT INTO event(id,title,event_date,status) VALUES (?,'Day1',NOW(),'OPEN')", id);
        db.update("INSERT INTO seat_grade VALUES (?,?,'VIP',100,?,?)", id,id,stock,stock);
    }

    @Test
    void compare() throws Exception {
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).startsWith("day1_");
        db.update("INSERT INTO users(id,email,name) WITH RECURSIVE u(n) AS (" +
                "SELECT 1 UNION ALL SELECT n+1 FROM u WHERE n<500) SELECT n,CONCAT(n,'@example.org'),'test' FROM u");
        seed(1, 2);
        direct.reserve(1L,1L,1L);
        assertThatThrownBy(() -> direct.reserve(1L,1L,1L)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(remaining(1)).isEqualTo(1);
        var timer = metrics.get("hikaricp.connections.acquire").timer();
        long before = timer.count();
        assertThatThrownBy(() -> gated.reserve(1L,1L,2L)).isInstanceOf(NotAdmittedException.class);
        assertThat(remaining(1)).isEqualTo(1);
        assertThat(timer.count() - before).isEqualTo(1); // remaining() alone queried MySQL
        run(2, 50, 50, false);
        run(3, 50, 50, true);
        for (int i = 0; i < 3; i++) {
            int base = 4 + 4*i;
            run(base, 500, 100, i%2 == 1);
            run(base+1, 500, 100, i%2 == 0);
            run(base+2, 500, 500, i%2 == 0);
            run(base+3, 500, 500, i%2 == 1);
        }
    }

    private int remaining(long id) {
        return db.queryForObject("SELECT remain_count FROM seat_grade WHERE id=?", Integer.class, id);
    }

    private void run(long id, int users, int stock, boolean limited) throws Exception {
        seed((int) id, stock);
        var acquisitions = metrics.get("hikaricp.connections.acquire").timer();
        long before = acquisitions.count();
        double wait = acquisitions.totalTime(TimeUnit.MILLISECONDS);
        var confirmed = new AtomicInteger();
        var futures = new ArrayList<Future<?>>();
        var start = System.nanoTime();
        try (var workers = Executors.newFixedThreadPool(100);
             var pump = Executors.newSingleThreadScheduledExecutor()) {
            if (limited) pump.scheduleWithFixedDelay(() -> queue.processQueue(id,10),0,50,TimeUnit.MILLISECONDS);
            for (long u=1; u<=users; u++) {
                final long user = u;
                futures.add(workers.submit(() -> {
                    try {
                        if (limited) {
                            queue.enterQueue(id,user);
                            while (!queue.isAdmitted(id,user)) {
                                if (System.nanoTime()-start > TimeUnit.SECONDS.toNanos(45)) {
                                    throw new IllegalStateException("admission timeout");
                                }
                                Thread.sleep(50);
                            }
                            gated.reserve(id,id,user);
                        } else {
                            direct.reserve(id,id,user);
                        }
                        confirmed.incrementAndGet();
                    } catch (SoldOutException expected) {
                        // Reconcile all successful writes against MySQL after the run.
                    }
                    return null;
                }));
            }
            for (var f : futures) f.get(50,TimeUnit.SECONDS);
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        long samples = acquisitions.count()-before;
        assertThat(samples).isEqualTo(users);
        double mean = (acquisitions.totalTime(TimeUnit.MILLISECONDS)-wait)/samples;
        int count = db.queryForObject("SELECT COUNT(*) FROM booking WHERE event_id=? AND status='CONFIRMED'",Integer.class,id);
        assertThat(count).isEqualTo(confirmed.get()).isEqualTo(Math.min(stock,users));
        assertThat(remaining(id)).isEqualTo(stock-count);
        System.out.printf("DAY1 gated=%s users=%d stock=%d confirmed=%d elapsedMs=%d acquisitions=%d meanAcquireMs=%.3f%n",
                limited,users,stock,count,elapsed,samples,mean);
    }
}
