package com.ticketing.api;

import com.ticketing.api.service.AdmissionBookingFacade;
import com.ticketing.api.service.SynchronousBookingService;
import com.ticketing.infra.redis.QueueService;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@Import(DayOneHttpTest.Endpoint.class)
@EnabledIfEnvironmentVariable(named = "DAY1_HTTP", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "ticket.http-test=true", "spring.jpa.show-sql=false",
        "spring.kafka.listener.auto-startup=false", "ticket.outbox.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=10", "ticket.queue.automatic=false",
        "ticket.queue.per-second=${DAY1_RATE:400}", "ticket.queue.max-active=20"})
class DayOneHttpTest {
    // Test-only loopback endpoints. Both responses represent a committed reservation.
    @RestController
    @ConditionalOnProperty(name = "ticket.http-test")
    static class Endpoint {
        @Autowired QueueService queue;
        @Autowired AdmissionBookingFacade gated;
        @Autowired SynchronousBookingService direct;
        @ExceptionHandler(Exception.class)
        @ResponseStatus(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
        String failure(Exception cause) {
            if (org.springframework.core.NestedExceptionUtils.getMostSpecificCause(cause)
                    instanceof java.sql.SQLTransientConnectionException) return "POOL_TIMEOUT";
            return cause.toString();
        }

        @PostMapping("/bench/{event}/{user}/{limited}")
        String book(@PathVariable("event") long event, @PathVariable("user") long user,
                    @PathVariable("limited") boolean limited) throws InterruptedException {
            if (Thread.currentThread().isVirtual() == (System.getenv("DAY1_CONTROL") != null))
                throw new IllegalStateException("Unexpected server thread type");
            if (!limited) return direct.reserve(event, event, user).getStatus() + ",0";
            long start = System.nanoTime();
            queue.enterQueue(event, user);
            while (!queue.isAdmitted(event, user)) {
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(15))
                    throw new IllegalStateException("admission timeout");
                Thread.sleep(25);
            }
            long waited = System.nanoTime() - start;
            return gated.reserve(event, event, user).getStatus() + "," + waited;
        }
    }

    @Autowired JdbcTemplate db;
    @Autowired HikariDataSource pool;
    @Autowired MeterRegistry metrics;
    @Autowired QueueService queue;
    @LocalServerPort int port;
    private final Path results = Path.of(System.getenv("DAY1_CSV"));

    @Test
    void compare() throws Exception {
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).startsWith("day1_");
        db.update("""
                INSERT INTO users(id,email,name)
                WITH RECURSIVE digits(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM digits WHERE n<99)
                SELECT 1+a.n*100+b.n, CONCAT(a.n,'-',b.n,'@example.org'),'load'
                FROM digits a CROSS JOIN digits b
                """);
        Files.writeString(results, "event,pool,gated,requests,confirmed,remaining,elapsedMs,httpP95Ms,httpP99Ms,queueP99Ms,meanAcquireMs,peakPending,timeouts,rowWaits,rowWaitMs,peakActive\n",
                StandardOpenOption.CREATE_NEW);
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY).build()) {
            long event = 0;
            int[] sizes = System.getenv("DAY1_CONTROL") == null ? new int[]{10,30,50} : new int[]{10};
            for (int size : sizes) {
                pool.setMaximumPoolSize(size);
                pool.setMinimumIdle(size);
                // Hikari grows lazily even after a change to minimumIdle.
                var held = new ArrayList<java.sql.Connection>();
                try {
                    for (int n = 0; n < size; n++) held.add(pool.getConnection());
                } finally {
                    for (var connection : held) connection.close();
                }
                run(client, ++event, size, false, 500);
                run(client, ++event, size, true, 500);
                assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isEqualTo(size);
                if (!"150".equals(System.getenv("DAY1_RATE"))) {
                    run(client, ++event, size, size == 30, 10000);
                }
                run(client, ++event, size, size != 30, 10000);
            }
        }
    }

    private long counter(String name) {
        return Long.parseLong(db.queryForMap("SHOW GLOBAL STATUS LIKE '" + name + "'").get("Value").toString());
    }

    private static double percentile(long[] sorted, int percent) {
        return sorted[(sorted.length * percent + 99)/100 - 1] / 1e6;
    }

    private void run(HttpClient client, long event, int size, boolean limited, int count) throws Exception {
        db.update("INSERT INTO event(id,title,event_date,status) VALUES (?,'HTTP',NOW(),'OPEN')",event);
        db.update("INSERT INTO seat_grade VALUES (?,?,'VIP',100,?,?)",event,event,count,count);
        long locks = counter("Innodb_row_lock_waits");
        long lockMs = counter("Innodb_row_lock_time");
        var acquire = metrics.get("hikaricp.connections.acquire").timer();
        var timeout = metrics.get("hikaricp.connections.timeout").counter();
        double failures = timeout.count();
        long samples = acquire.count();
        double total = acquire.totalTime(TimeUnit.MILLISECONDS);
        long[] http = new long[count], waiting = new long[count];
        var peak = new AtomicInteger();
        var active = new AtomicInteger();
        var next = new AtomicInteger();
        var rejected = new AtomicInteger();
        var tasks = new ArrayList<Future<?>>();
        long started = System.nanoTime();
        try (var ticker = Executors.newScheduledThreadPool(2);
             var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            ticker.scheduleAtFixedRate(() -> {
                var stats = pool.getHikariPoolMXBean();
                peak.accumulateAndGet(stats.getThreadsAwaitingConnection(), Math::max);
                active.accumulateAndGet(stats.getActiveConnections(), Math::max);
            },0,10,TimeUnit.MILLISECONDS);
            if (limited) ticker.scheduleWithFixedDelay(() -> queue.processQueue(event,10),0,25,TimeUnit.MILLISECONDS);
            for (int i=0; i<100; i++) {
                tasks.add(clients.submit(() -> {
                    for (int n; (n=next.getAndIncrement())<count;) {
                        var uri = URI.create("http://127.0.0.1:" + port + "/bench/" + event + "/" + (n+1) + "/" + limited);
                        var req = HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody())
                                .timeout(Duration.ofSeconds(25)).build();
                        long start = System.nanoTime();
                        var res = client.send(req, HttpResponse.BodyHandlers.ofString());
                        http[n] = System.nanoTime()-start;
                        if (res.statusCode()==500 && res.body().equals("POOL_TIMEOUT")) {
                            rejected.incrementAndGet();
                            continue;
                        }
                        if (res.statusCode()!=200 || !res.body().startsWith("CONFIRMED,"))
                            throw new IllegalStateException(res.statusCode() + " " + res.body());
                        waiting[n] = Long.parseLong(res.body().split(",")[1]);
                    }
                    return null;
                }));
            }
            for (var task : tasks) task.get(180,TimeUnit.SECONDS);
        }
        long elapsed = (System.nanoTime()-started)/1_000_000;
        assertThat(acquire.count()-samples).isEqualTo(count-rejected.get());
        double mean = (acquire.totalTime(TimeUnit.MILLISECONDS)-total)/(count-rejected.get());
        double timeouts = timeout.count()-failures;
        locks = counter("Innodb_row_lock_waits") - locks;
        lockMs = counter("Innodb_row_lock_time") - lockMs;
        int confirmed = db.queryForObject("SELECT COUNT(DISTINCT user_id) FROM booking WHERE event_id=? AND status='CONFIRMED'",Integer.class,event);
        int remaining = db.queryForObject("SELECT remain_count FROM seat_grade WHERE id=?",Integer.class,event);
        assertThat(timeouts).isEqualTo((double) rejected.get());
        assertThat(confirmed).isEqualTo(count-rejected.get());
        assertThat(remaining).isEqualTo(rejected.get());
        Arrays.sort(http);
        Arrays.sort(waiting);
        Files.writeString(results, String.format(Locale.ROOT,"%d,%d,%s,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.3f,%d,%.0f,%d,%d,%d%n",
                event,size,limited,count,confirmed,remaining,elapsed,percentile(http,95),percentile(http,99),
                percentile(waiting,99),mean,peak.get(),timeouts,locks,lockMs,active.get()),StandardOpenOption.APPEND);
    }
}
