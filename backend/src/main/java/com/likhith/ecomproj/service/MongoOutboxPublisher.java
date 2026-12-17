package com.likhith.ecomproj.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.model.CatalogEvent;
import com.likhith.ecomproj.model.mongo.MongoOutboxEvent;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.mongo.MongoOutboxRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Drains MongoDB-side outbox events to Kafka `catalog-events` so authoritative MongoDB
 * descriptive updates propagate reliably without cross-DB 2PC or dual-writes.
 */
@Service
@ConditionalOnProperty(name = "app.mongodb.enabled", havingValue = "true")
@Slf4j
public class MongoOutboxPublisher {

    private static final int MAX_RETRIES = 5;

    @Autowired(required = false)
    private MongoOutboxRepo mongoOutboxRepo;

    @Autowired(required = false)
    @Qualifier("genericKafkaTemplate")
    private KafkaTemplate<String, Object> genericKafkaTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 5000)
    public void publishPendingMongoEvents() {
        if (mongoOutboxRepo == null || genericKafkaTemplate == null) {
            return;
        }
        List<MongoOutboxEvent> pending = mongoOutboxRepo
                .findByStatusAndRetryCountLessThanOrderByCreatedAtAsc("PENDING", MAX_RETRIES);
        if (pending.isEmpty()) {
            return;
        }

        for (MongoOutboxEvent evt : pending) {
            try {
                CatalogEvent ce = new CatalogEvent();
                ce.setEventId(evt.getEventId());
                ce.setEventType(evt.getEventType());
                ce.setSchemaVersion(evt.getSchemaVersion());
                ce.setProductId(evt.getProductId() != null ? evt.getProductId() : 0);
                ce.setOccurredAt(evt.getCreatedAt() != null ? evt.getCreatedAt().getTime() : System.currentTimeMillis());

                if (!"PRODUCT_DOC_DELETED".equals(evt.getEventType()) && evt.getPayload() != null) {
                    ProductCatalogDocument doc = objectMapper.readValue(evt.getPayload(), ProductCatalogDocument.class);
                    ce.setName(doc.getName());
                    ce.setBrand(doc.getBrand());
                    ce.setCategory(doc.getCategory());
                    ce.setDescription(doc.getDescription());
                    ce.setAttributes(doc.getAttributes());
                }

                genericKafkaTemplate.send("catalog-events", String.valueOf(ce.getProductId()), ce)
                        .get(5, TimeUnit.SECONDS);
                evt.setStatus("PUBLISHED");
                evt.setProcessedAt(new Date());
                mongoOutboxRepo.save(evt);
            } catch (Exception e) {
                evt.setRetryCount(evt.getRetryCount() + 1);
                if (evt.getRetryCount() >= MAX_RETRIES) {
                    evt.setStatus("FAILED");
                }
                mongoOutboxRepo.save(evt);
                log.warn("MongoOutboxPublisher failed event {}: {}", evt.getEventId(), e.getMessage());
            }
        }
    }
}
