package com.likhith.ecomproj.config;

import com.likhith.ecomproj.model.CatalogEvent;
import com.likhith.ecomproj.model.OrderPlacedEvent;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.serialization.Deserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;

import java.util.Map;

/**
 * Topic-aware JSON deserializer used behind Spring Kafka's ErrorHandlingDeserializer.
 * Preserves __TypeId__ header resolution when present, and falls back to the topic's
 * canonical event type for plain JSON messages published without Spring type headers.
 */
public class TopicAwareJsonDeserializer implements Deserializer<Object> {

    private final JsonDeserializer<OrderPlacedEvent> orderDeserializer = new JsonDeserializer<>(OrderPlacedEvent.class);
    private final JsonDeserializer<CatalogEvent> catalogDeserializer = new JsonDeserializer<>(CatalogEvent.class);
    private final JsonDeserializer<Object> defaultDeserializer = new JsonDeserializer<>(Object.class);

    @Override
    public void configure(Map<String, ?> configs, boolean isKey) {
        orderDeserializer.configure(configs, isKey);
        catalogDeserializer.configure(configs, isKey);
        defaultDeserializer.configure(configs, isKey);
        orderDeserializer.addTrustedPackages("*");
        catalogDeserializer.addTrustedPackages("*");
        defaultDeserializer.addTrustedPackages("*");
    }

    private JsonDeserializer<?> delegateFor(String topic) {
        if ("order-events".equals(topic)) {
            return orderDeserializer;
        }
        if ("catalog-events".equals(topic)) {
            return catalogDeserializer;
        }
        return defaultDeserializer;
    }

    @Override
    public Object deserialize(String topic, byte[] data) {
        return delegateFor(topic).deserialize(topic, data);
    }

    @Override
    public Object deserialize(String topic, Headers headers, byte[] data) {
        return delegateFor(topic).deserialize(topic, headers, data);
    }

    @Override
    public void close() {
        orderDeserializer.close();
        catalogDeserializer.close();
        defaultDeserializer.close();
    }
}
