package com.likhith.ecomproj.service;

import com.likhith.ecomproj.model.CatalogEvent;
import com.likhith.ecomproj.model.ProcessedEvent;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.ProcessedEventRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Idempotent Kafka consumer for `catalog-events` synchronizing derived search projections,
 * Redis caches, and pgvector product embeddings. Handles duplicates and out-of-order events,
 * and avoids unnecessary Gemini embedding API calls for price-only or stock-only updates.
 */
@Service
@Slf4j
public class CatalogSyncConsumer {

    @Autowired
    private ProcessedEventRepo processedEventRepo;

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private ProductSearchProjectionService projectionService;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired(required = false)
    private StockReservationService stockReservationService;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    private final Map<Integer, Long> latestOccurredAtByProduct = new ConcurrentHashMap<>();

    @KafkaListener(
            topics = "catalog-events",
            groupId = "catalog-sync-group",
            autoStartup = "${spring.kafka.listener.auto-startup:true}"
    )
    public void handleCatalogEvent(CatalogEvent event) {
        if (event == null || event.getEventId() == null || event.getEventType() == null) {
            return;
        }

        // 1. Idempotency check
        if (processedEventRepo.existsByEventIdAndEventType(event.getEventId(), event.getEventType())) {
            log.debug("Ignoring duplicate catalog event {} ({})", event.getEventId(), event.getEventType());
            return;
        }

        // 2. Out-of-order check
        long lastTs = latestOccurredAtByProduct.getOrDefault(event.getProductId(), 0L);
        if (event.getOccurredAt() > 0 && event.getOccurredAt() < lastTs) {
            log.info("Ignoring stale out-of-order catalog event {} for product {} (occurredAt={} < latest={})",
                    event.getEventId(), event.getProductId(), event.getOccurredAt(), lastTs);
            markProcessed(event);
            return;
        }

        try {
            String type = event.getEventType();
            if ("PRODUCT_DELETED".equals(type) || "PRODUCT_DOC_DELETED".equals(type)) {
                embeddingService.deleteEmbedding(event.getProductId());
            } else if ("PRODUCT_PRICE_UPDATED".equals(type) || "INVENTORY_UPDATED".equals(type)) {
                // Only update search projection & evict cache — do NOT regenerate embeddings!
                Product product = productRepo.findById(event.getProductId()).orElse(null);
                if (product != null) {
                    projectionService.upsertProjection(product, event.getAttributes());
                }
            } else {
                // Descriptive or creation update: update projection + incremental embedding (hash-guarded)
                embeddingService.indexProductIfNeeded(event.getProductId(), false);
            }

            if (stockReservationService != null) {
                stockReservationService.evictProductCaches(event.getProductId());
            }
            if (event.getOccurredAt() > lastTs) {
                latestOccurredAtByProduct.put(event.getProductId(), event.getOccurredAt());
            }
            markProcessed(event);
        } catch (Exception ex) {
            if (meterRegistry != null) {
                meterRegistry.counter("catalog.sync.failures", "eventType", event.getEventType()).increment();
            }
            throw ex;
        }
    }

    private void markProcessed(CatalogEvent event) {
        try {
            ProcessedEvent pe = new ProcessedEvent();
            pe.setEventId(event.getEventId());
            pe.setEventType(event.getEventType());
            pe.setAggregateId(String.valueOf(event.getProductId()));
            pe.setProcessedAt(new Date());
            processedEventRepo.save(pe);
        } catch (DataIntegrityViolationException ignored) {
        }
    }
}
