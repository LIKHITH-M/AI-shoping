package com.likhith.ecomproj.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.MongoOutboxEvent;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.mongo.MongoOutboxRepo;
import com.likhith.ecomproj.repo.mongo.ProductCatalogRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Manages authoritative descriptive catalog documents, category-specific attributes,
 * media references, and MongoDB-side outbox events. Degrades gracefully when MongoDB is disabled.
 */
@Service
@Slf4j
public class CatalogDocumentService {

    @Autowired(required = false)
    private ProductCatalogRepo productCatalogRepo;

    @Autowired(required = false)
    private MongoOutboxRepo mongoOutboxRepo;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    public boolean isEnabled() {
        return productCatalogRepo != null;
    }

    public Optional<ProductCatalogDocument> findByProductId(int productId) {
        if (productCatalogRepo == null) {
            return Optional.empty();
        }
        try {
            return productCatalogRepo.findByProductId(productId);
        } catch (Exception e) {
            log.warn("MongoDB lookup failed for productId {}: {}", productId, e.getMessage());
            return Optional.empty();
        }
    }

    public List<ProductCatalogDocument> findByProductIds(List<Integer> productIds) {
        if (productCatalogRepo == null || productIds == null || productIds.isEmpty()) {
            return List.of();
        }
        try {
            return productCatalogRepo.findByProductIdIn(productIds);
        } catch (Exception e) {
            log.warn("MongoDB batch lookup failed: {}", e.getMessage());
            return List.of();
        }
    }

    public ProductCatalogDocument upsertProductDocument(
            Product product,
            String description,
            Map<String, Object> attributes,
            Map<String, Object> metadata,
            ProductCatalogDocument.MediaAsset newPrimaryMedia,
            boolean replaceMedia,
            String eventType) {

        if (productCatalogRepo == null) {
            return null;
        }

        ProductCatalogDocument doc = productCatalogRepo.findByProductId(product.getId())
                .orElseGet(ProductCatalogDocument::new);

        doc.setProductId(product.getId());
        doc.setName(product.getName());
        doc.setBrand(product.getBrand() != null ? product.getBrand() : "");
        doc.setCategory(product.getCategory() != null ? product.getCategory() : "");
        doc.setDescription(description != null ? description : (product.getDescription() != null ? product.getDescription() : ""));

        if (attributes != null) {
            doc.setAttributes(new LinkedHashMap<>(attributes));
        } else if (doc.getAttributes() == null) {
            doc.setAttributes(new LinkedHashMap<>());
        }

        if (metadata != null) {
            doc.setMetadata(new LinkedHashMap<>(metadata));
        } else if (doc.getMetadata() == null) {
            doc.setMetadata(new LinkedHashMap<>());
        }

        if (doc.getMedia() == null) {
            doc.setMedia(new ArrayList<>());
        }
        if (newPrimaryMedia != null) {
            if (replaceMedia) {
                doc.getMedia().clear();
            } else {
                doc.getMedia().forEach(m -> m.setPrimary(false));
            }
            newPrimaryMedia.setPrimary(true);
            doc.getMedia().add(newPrimaryMedia);
        }

        doc.setSchemaVersion(1);
        doc.setCatalogVersion(doc.getCatalogVersion() == null ? 1L : doc.getCatalogVersion() + 1L);
        doc.setUpdatedAt(new Date());

        ProductCatalogDocument saved = productCatalogRepo.save(doc);
        recordMongoOutbox(eventType, product.getId(), saved);
        return saved;
    }

    public void deleteByProductId(int productId) {
        if (productCatalogRepo == null) {
            return;
        }
        try {
            productCatalogRepo.deleteByProductId(productId);
            recordMongoOutbox("PRODUCT_DOC_DELETED", productId, Map.of("productId", productId));
        } catch (Exception e) {
            log.warn("Failed deleting MongoDB doc for productId {}: {}", productId, e.getMessage());
        }
    }

    public List<ProductCatalogDocument> findAllDocuments() {
        if (productCatalogRepo == null) {
            return List.of();
        }
        return productCatalogRepo.findAll();
    }

    private void recordMongoOutbox(String eventType, int productId, Object payloadObj) {
        if (mongoOutboxRepo == null || objectMapper == null || eventType == null) {
            return;
        }
        try {
            MongoOutboxEvent outbox = new MongoOutboxEvent();
            outbox.setEventId(UUID.randomUUID().toString());
            outbox.setEventType(eventType);
            outbox.setSchemaVersion(1);
            outbox.setProductId(productId);
            outbox.setPayload(objectMapper.writeValueAsString(payloadObj));
            outbox.setStatus("PENDING");
            outbox.setCreatedAt(new Date());
            mongoOutboxRepo.save(outbox);
        } catch (Exception e) {
            log.warn("Failed writing MongoOutboxEvent for productId {}: {}", productId, e.getMessage());
        }
    }
}
