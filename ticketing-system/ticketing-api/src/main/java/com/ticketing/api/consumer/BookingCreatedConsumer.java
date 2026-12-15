package com.ticketing.api.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.dto.BookingEvent;
import com.ticketing.api.service.BookingProcessor;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class BookingCreatedConsumer {
    private final BookingProcessor processor;
    private final ObjectMapper mapper;

    @KafkaListener(topics = "booking-created", groupId = "booking-processor", concurrency = "3")
    public void consume(String message, Acknowledgment ack) throws JsonProcessingException {
        processor.process(mapper.readValue(message, BookingEvent.class));
        ack.acknowledge();
    }
}
