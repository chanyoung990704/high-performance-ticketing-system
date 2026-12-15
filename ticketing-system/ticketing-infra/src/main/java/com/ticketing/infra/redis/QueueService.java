package com.ticketing.infra.redis;

import com.ticketing.domain.dto.QueueStatusResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class QueueService {

    private final StringRedisTemplate redisTemplate;

    private static final String QUEUE_KEY = "queue:%d";
    private static final String REMAIN_KEY = "remain:%d:%d";
    private static final String ACTIVE_KEY = "admitted:%d";
    private static final String BOOKED_KEY = "booked:%d";


    private static final String DECREASE_STOCK_SCRIPT = 
            "local remain = tonumber(redis.call('GET', KEYS[1])) " +
            "if remain == nil or remain <= 0 then " +
            "    return 0 " +
            "end " +
            "redis.call('DECR', KEYS[1]) " +
            "return 1";

    @Value("${ticket.queue.per-second:10}")
    private int rate;
    @Value("${ticket.queue.max-active:100}")
    private int capacity;
    @Value("${ticket.queue.ttl-ms:300000}")
    private long ttl;
    @Value("${ticket.queue.automatic:true}")
    private boolean automatic;

    private static final String EVENTS = "queue-events";
    private static final String CLOCK = """
            local t = redis.call('TIME')
            local now = tonumber(t[1])*1000 + math.floor(tonumber(t[2])/1000)
            """;
    private static final DefaultRedisScript<Long> ENTER = new DefaultRedisScript<>(CLOCK + """
            if tonumber(redis.call('ZSCORE',KEYS[2],ARGV[1]) or 0) > now then return -1 end
            redis.call('SADD',KEYS[3],ARGV[2])
            redis.call('ZADD',KEYS[1],'NX',now,ARGV[1])
            return redis.call('ZRANK',KEYS[1],ARGV[1])
            """, Long.class);

    private static final DefaultRedisScript<Long> ADMIT = new DefaultRedisScript<>(CLOCK + """
            redis.call('ZREMRANGEBYSCORE',KEYS[2],'-inf',now)
            redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now-1800000)
            local budget = tonumber(ARGV[2]) - tonumber(redis.call('GET',KEYS[4]) or 0)
            local slots = tonumber(ARGV[3])-redis.call('ZCARD',KEYS[2])
            local n = math.min(budget, slots, tonumber(ARGV[1]), redis.call('ZCARD',KEYS[1]))
            if n > 0 then
                local members = redis.call('ZPOPMIN',KEYS[1],n)
                for i=1,#members,2 do
                    redis.call('ZADD',KEYS[2],now+tonumber(ARGV[4]),members[i])
                end
                redis.call('PEXPIRE',KEYS[2],ARGV[4])
                if redis.call('INCRBY',KEYS[4],n)==n then redis.call('PEXPIRE',KEYS[4],1000) end
            end
            if redis.call('ZCARD',KEYS[1])==0 then redis.call('SREM',KEYS[3],ARGV[5]) end
            return n
            """, Long.class);

    private static final DefaultRedisScript<Long> STATUS = new DefaultRedisScript<>(CLOCK + """
            if tonumber(redis.call('ZSCORE',KEYS[2],ARGV[1]) or 0) > now then
                if ARGV[2]=='consume' then redis.call('ZREM',KEYS[2],ARGV[1]) end
                return -1
            end
            return redis.call('ZRANK',KEYS[1],ARGV[1]) or -2
            """, Long.class);

    private List<String> keys(Long eventId) {
        return List.of(QUEUE_KEY.formatted(eventId), ACTIVE_KEY.formatted(eventId));
    }

    public long enterQueue(Long eventId, Long userId) {
        return redisTemplate.execute(ENTER, List.of(QUEUE_KEY.formatted(eventId),
                ACTIVE_KEY.formatted(eventId), EVENTS), userId.toString(), eventId.toString());
    }

    @Scheduled(fixedDelayString = "${ticket.queue.interval-ms:1000}")
    public void scheduleQueueProcess() {
        if (!automatic) return;
        Set<String> events = redisTemplate.opsForSet().members(EVENTS);
        if (events == null) return;
        for (String event : events) {
            try {
                processQueue(Long.valueOf(event), rate);
            } catch (RuntimeException error) {
                log.error("입장 처리 실패 event={}", event, error);
            }
        }
    }

    public void processQueue(Long eventId, int batchSize) {
        redisTemplate.execute(ADMIT, List.of(QUEUE_KEY.formatted(eventId),
                        ACTIVE_KEY.formatted(eventId), EVENTS, "admissions:" + eventId),
                Integer.toString(batchSize), Integer.toString(rate), Integer.toString(capacity),
                Long.toString(ttl), eventId.toString());
    }

    public void cleanExpiredQueue(Long eventId) {
        redisTemplate.opsForZSet().removeRangeByScore(QUEUE_KEY.formatted(eventId),
                0, System.currentTimeMillis() - Duration.ofMinutes(30).toMillis());
    }

    public QueueStatusResponse getStatus(Long eventId, Long userId) {
        long rank = redisTemplate.execute(STATUS, keys(eventId), userId.toString(), "read");
        if (rank == -1) return QueueStatusResponse.admitted();
        if (rank == -2) return QueueStatusResponse.notFound();
        return QueueStatusResponse.waiting(rank + 1, rank / rate + 1);
    }

    public boolean isAdmitted(Long eventId, Long userId) {
        return redisTemplate.execute(STATUS, keys(eventId), userId.toString(), "read") == -1;
    }

    public boolean consumeAdmission(Long eventId, Long userId) {
        return redisTemplate.execute(STATUS, keys(eventId), userId.toString(), "consume") == -1;
    }

    /**
     * 중복 예매 여부 확인
     */
    public boolean isAlreadyBooked(Long eventId, Long userId) {
        String bookedKey = String.format(BOOKED_KEY, eventId);
        return Boolean.TRUE.equals(redisTemplate.opsForSet().isMember(bookedKey, String.valueOf(userId)));
    }

    /**
     * 예매 완료 처리 (중복 방지 세트 추가)
     */
    public void markAsBooked(Long eventId, Long userId) {
        String bookedKey = String.format(BOOKED_KEY, eventId);
        redisTemplate.opsForSet().add(bookedKey, String.valueOf(userId));
    }

    /**
     * Redis 재고 복구 (트랜잭션 롤백 시 사용)
     */
    public void increaseStock(Long eventId, Long gradeId) {
        String key = String.format(REMAIN_KEY, eventId, gradeId);
        redisTemplate.opsForValue().increment(key);
    }

    /**
     * Lua Script 기반 원자적 재고 감소
     */
    public boolean decreaseStock(Long eventId, Long gradeId) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(DECREASE_STOCK_SCRIPT, Long.class);
        String key = String.format(REMAIN_KEY, eventId, gradeId);
        Long result = redisTemplate.execute(script, Collections.singletonList(key));
        return Long.valueOf(1L).equals(result);
    }

    /**
     * 테스트용 재고 초기 설정
     */
    public void setStock(Long eventId, Long gradeId, int count) {
        String key = String.format(REMAIN_KEY, eventId, gradeId);
        redisTemplate.opsForValue().set(key, String.valueOf(count));
    }
}
