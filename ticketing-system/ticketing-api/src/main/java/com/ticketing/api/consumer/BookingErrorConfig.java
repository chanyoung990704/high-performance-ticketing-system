package com.ticketing.api.consumer;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;
import java.util.concurrent.TimeUnit;

@Configuration
public class BookingErrorConfig {
    @Bean
    DefaultErrorHandler bookingErrorHandler(KafkaTemplate<String, Object> kafka) {
        var handler = new DefaultErrorHandler((record, cause) -> {
            if (!"booking-created".equals(record.topic()) && !"reservation-command".equals(record.topic())) {
                throw new IllegalStateException("DLQ processing failed; retain offset", cause);
            }
            try {
                kafka.send(record.topic() + ".DLQ", (String) record.key(), record.value())
                        .get(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (Exception e) {
                throw new IllegalStateException("DLQ publication failed", e);
            }
        }, new FixedBackOff(500, 2));
        handler.setCommitRecovered(true);
        return handler;
    }
}
