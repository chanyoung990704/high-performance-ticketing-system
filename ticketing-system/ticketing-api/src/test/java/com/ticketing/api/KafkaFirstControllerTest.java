package com.ticketing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ticketing.api.dto.BookingRequest;
import com.ticketing.api.exception.NotAdmittedException;
import com.ticketing.api.first.KafkaFirstController;
import com.ticketing.infra.redis.QueueService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class KafkaFirstControllerTest {
    @Test
    @SuppressWarnings("unchecked")
    void submitOnlyAcknowledgesBrokerSuccessAndDoesNotQueryMysql() {
        var db = mock(JdbcTemplate.class);
        var queue = mock(QueueService.class);
        KafkaTemplate<String,Object> kafka = mock(KafkaTemplate.class);
        var controller = new KafkaFirstController(queue,new ObjectMapper(),kafka,db);
        var key = UUID.randomUUID();
        var request = new BookingRequest(8L,1L,2L);
        assertThatThrownBy(() -> controller.submit(8L,request,key)).isInstanceOf(NotAdmittedException.class);
        verifyNoInteractions(kafka,db);

        when(queue.consumeAdmission(1L,8L)).thenReturn(true);
        when(kafka.send(eq("reservation-command"),anyString(),anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")))
                .thenReturn(CompletableFuture.completedFuture(null));
        var first = controller.submit(8L,request,key);
        var retry = controller.submit(8L,request,key);
        assertThat(first.getStatusCode().value()).isEqualTo(503);
        assertThat(first.getBody().status()).isEqualTo("UNKNOWN");
        assertThat(retry.getStatusCode().value()).isEqualTo(202);
        assertThat(retry.getBody().requestId()).isEqualTo(first.getBody().requestId());
        var keys = ArgumentCaptor.forClass(String.class);
        verify(kafka,times(2)).send(eq("reservation-command"),keys.capture(),anyString());
        assertThat(keys.getAllValues()).containsOnly(first.getBody().requestId().toString());
        verifyNoInteractions(db);
    }
}
