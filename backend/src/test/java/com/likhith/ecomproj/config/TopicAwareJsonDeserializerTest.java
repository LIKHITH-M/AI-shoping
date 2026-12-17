package com.likhith.ecomproj.config;

import com.likhith.ecomproj.model.CatalogEvent;
import com.likhith.ecomproj.model.OrderPlacedEvent;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TopicAwareJsonDeserializerTest {

    @Test
    void deserializesHeaderlessOrderAndCatalogEventsAndRejectsPoisonJson() {
        try (TopicAwareJsonDeserializer deserializer = new TopicAwareJsonDeserializer()) {
            deserializer.configure(Map.of(), false);

            byte[] orderBytes = "{\"eventId\":\"e1\",\"orderId\":\"o1\",\"username\":\"u1\"}"
                    .getBytes(StandardCharsets.UTF_8);
            Object orderObj = deserializer.deserialize("order-events", new RecordHeaders(), orderBytes);
            assertInstanceOf(OrderPlacedEvent.class, orderObj);
            assertEquals("o1", ((OrderPlacedEvent) orderObj).getOrderId());

            byte[] catalogBytes = "{\"eventId\":\"c1\",\"eventType\":\"PRODUCT_UPDATED\",\"productId\":5}"
                    .getBytes(StandardCharsets.UTF_8);
            Object catalogObj = deserializer.deserialize("catalog-events", new RecordHeaders(), catalogBytes);
            assertInstanceOf(CatalogEvent.class, catalogObj);
            assertEquals(5, ((CatalogEvent) catalogObj).getProductId());

            byte[] poisonBytes = "{NOT_VALID_JSON_POISON_PILL}".getBytes(StandardCharsets.UTF_8);
            assertThrows(SerializationException.class,
                    () -> deserializer.deserialize("order-events", new RecordHeaders(), poisonBytes));
        }
    }
}
