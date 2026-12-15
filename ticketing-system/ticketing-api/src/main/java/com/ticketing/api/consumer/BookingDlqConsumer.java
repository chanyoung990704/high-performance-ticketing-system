package com.ticketing.api.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.dto.BookingEvent;
import com.ticketing.api.service.BookingProcessor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class BookingDlqConsumer {
    private final BookingProcessor processor;
    private final ObjectMapper mapper;

    @KafkaListener(topics = "booking-created.DLQ", groupId = "dlq-processor")
    public void consumeDlq(String message, Acknowledgment ack) {
        try {
            processor.fail(mapper.readValue(message, BookingEvent.class));
        } catch (JsonProcessingException | IllegalArgumentException | java.util.NoSuchElementException invalid) {
            log.error("Cannot associate DLQ record with a booking. Inspect retained DLQ record.", invalid);
        }
        ack.acknowledge();
    }
}
