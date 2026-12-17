package com.likhith.ecomproj.service;

import com.likhith.ecomproj.model.OrderPlacedEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
public class OrderEventProducer {

    private static final String TOPIC = "order-events";

    @Autowired
    private KafkaTemplate<String, OrderPlacedEvent> kafkaTemplate;

    public void publishOrderPlacedEvent(OrderPlacedEvent event) {
        try {
            kafkaTemplate.send(TOPIC, event.getOrderId(), event).whenComplete((result, ex) -> {
                if (ex == null) {
                    System.out.println("✅ Published OrderPlacedEvent to Kafka for order: " + event.getOrderId());
                } else {
                    System.err.println("❌ Failed to publish OrderPlacedEvent to Kafka: " + ex.getMessage());
                }
            });
        } catch (Exception e) {
            System.err.println("Kafka is not available, skipping event publish: " + e.getMessage());
        }
    }

    /**
     * Synchronously awaits Kafka broker acknowledgment so callers like OutboxPublisher
     * only mark events PUBLISHED once the broker confirms receipt.
     */
    public void publishOrderPlacedEventSync(OrderPlacedEvent event) {
        try {
            kafkaTemplate.send(TOPIC, event.getOrderId(), event).get(5, TimeUnit.SECONDS);
            System.out.println("✅ Published OrderPlacedEvent to Kafka for order: " + event.getOrderId());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing OrderPlacedEvent to Kafka", ie);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to publish OrderPlacedEvent to Kafka: " + e.getMessage(), e);
        }
    }
}
