package dev.ledgerguard.payment;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Publishes outbox rows to Kafka. Rows are marked only after the broker confirms, so delivery is
 * at-least-once and consumers must tolerate repeats. SKIP LOCKED lets several instances run together.
 */
@Component
class OutboxRelay {
    private record Message(long id, String topic, String messageKey, String payload, String traceParent) {
        ProducerRecord<String, String> toRecord() {
            var record = new ProducerRecord<>(topic, messageKey, payload);
            if (traceParent != null) {
                record.headers().add("traceparent", traceParent.getBytes(StandardCharsets.UTF_8));
            }
            return record;
        }
    }

    private final JdbcClient db;
    private final KafkaTemplate<String, String> kafka;

    OutboxRelay(JdbcClient db, KafkaTemplate<String, String> kafka) {
        this.db = db;
        this.kafka = kafka;
    }

    @Scheduled(fixedDelayString = "${ledgerguard.outbox-delay-ms}")
    @Transactional
    public void publish() throws Exception {
        var batch = db.sql("""
                        SELECT id, topic, message_key, payload, trace_parent FROM outbox
                        WHERE published_at IS NULL ORDER BY id LIMIT 200 FOR UPDATE SKIP LOCKED""")
                .query(Message.class).list();
        if (batch.isEmpty()) {
            return;
        }
        var sends = batch.stream().map(m -> kafka.send(m.toRecord()))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(sends).get(10, TimeUnit.SECONDS);
        db.sql("UPDATE outbox SET published_at = now() WHERE id IN (:ids)")
                .param("ids", batch.stream().map(Message::id).toList()).update();
    }

    @Bean
    static NewTopic submitTopic() {
        return TopicBuilder.name(PaymentService.SUBMIT_TOPIC).partitions(3).replicas(1).build();
    }
}
