package com.likhith.ecomproj.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.dto.ProductPayloadDTO;
import com.likhith.ecomproj.dto.ProductSummaryDTO;
import com.likhith.ecomproj.model.OutboxEvent;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.OutboxEventRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

@Service
@Slf4j
public class ProductService {

    @Autowired
    private ProductRepo repo;

    @Autowired(required = false)
    private CatalogDocumentService catalogDocumentService;

    @Autowired(required = false)
    private MediaStorageService mediaStorageService;

    @Autowired(required = false)
    private OutboxEventRepo outboxEventRepo;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    public List<Product> getAllProducts() {
        return repo.findAll();
    }

    
    // NOT cached.
    // Reason: Page<T> requires extra serialization config and is used by admin workflows,
    // not the high-traffic browse path. The non-paginated overload above is the hot path.
    public Page<ProductSummaryDTO> getAllProductSummaries(Pageable pageable) {
        return repo.findAllSummary(pageable); // Intentionally NOT cached
    }

    // Cache behaviour:
    // - First call: queries MySQL, stores at Redis key "products::all" (TTL: 10 min).
    // - Subsequent calls within TTL: returns cached list - NO SQL executed.
    // - After TTL or eviction: re-queries MySQL and re-populates cache.
    @Cacheable(value = "products", key = "'all'")  
    public List<ProductSummaryDTO> getAllProductSummaries() {
        return repo.findAllSummary();
    }

    // Redis key: "product::1", "product::42", etc.
    // TTL: 30 minutes (configured in RedisConfig.java).
    // null (product not found) is NOT cached (disableCachingNullValues in RedisConfig).
    @Cacheable(value = "product", key = "#id")       
    public Product getProduct(int id) {
        return repo.findById(id).orElse(null);
    }

    @Cacheable(value = "product_detail", key = "#id")
    public ProductDetailDTO getProductDetail(int id) {
        Product product = getProduct(id);
        if (product == null) {
            return null;
        }
        ProductCatalogDocument doc = (catalogDocumentService != null && catalogDocumentService.isEnabled())
                ? catalogDocumentService.findByProductId(id).orElse(null)
                : null;
        return ProductDetailDTO.from(product, doc);
    }

    public MediaStorageService.RetrievedObject getProductImage(int productId) {
        if (catalogDocumentService != null && catalogDocumentService.isEnabled()
                && mediaStorageService != null && mediaStorageService.isEnabled()) {
            Optional<ProductCatalogDocument> docOpt = catalogDocumentService.findByProductId(productId);
            if (docOpt.isPresent() && docOpt.get().getMedia() != null && !docOpt.get().getMedia().isEmpty()) {
                ProductCatalogDocument.MediaAsset primary = docOpt.get().getMedia().stream()
                        .filter(ProductCatalogDocument.MediaAsset::isPrimary)
                        .findFirst()
                        .orElse(docOpt.get().getMedia().get(0));
                MediaStorageService.RetrievedObject obj = mediaStorageService.getObject(primary.getObjectKey());
                if (obj != null && obj.bytes() != null) {
                    return obj;
                }
            }
        }
        Product product = getProduct(productId);
        if (product != null && product.getImageData() != null) {
            String ct = product.getImageType() != null ? product.getImageType() : "image/jpeg";
            return new MediaStorageService.RetrievedObject(product.getImageData(), ct);
        }
        return null;
    }

    @Transactional
    @CacheEvict(value = "products", key = "'all'")
    public Product addProduct(Product product, MultipartFile imageFile) throws IOException {
        return addProduct(product, imageFile, null, null);
    }

    @Transactional
    @CacheEvict(value = "products", key = "'all'")
    public ProductDetailDTO addProduct(ProductPayloadDTO payload, MultipartFile imageFile) throws IOException {
        Product product = payload.toProductEntity();
        Product saved = addProduct(product, imageFile, payload.getAttributes(), payload.getMetadata());
        ProductCatalogDocument doc = (catalogDocumentService != null && catalogDocumentService.isEnabled())
                ? catalogDocumentService.findByProductId(saved.getId()).orElse(null)
                : null;
        return ProductDetailDTO.from(saved, doc);
    }

    private Product addProduct(
            Product product,
            MultipartFile imageFile,
            Map<String, Object> attributes,
            Map<String, Object> metadata) throws IOException {

        boolean useSeaweed = mediaStorageService != null && mediaStorageService.isEnabled();
        if (imageFile != null && !imageFile.isEmpty()) {
            product.setImageName(imageFile.getOriginalFilename());
            product.setImageType(imageFile.getContentType());
            if (!useSeaweed) {
                product.setImageData(imageFile.getBytes());
            } else {
                product.setImageData(null);
            }
        }
        product.setAvailable(product.getStockQuantity() > 0);

        Product saved = repo.save(product);

        ProductCatalogDocument.MediaAsset mediaAsset = null;
        if (useSeaweed && imageFile != null && !imageFile.isEmpty()) {
            MediaStorageService.StoredObject stored = mediaStorageService.uploadProductImage(saved.getId(), imageFile);
            mediaAsset = new ProductCatalogDocument.MediaAsset(
                    stored.objectKey(),
                    stored.bucket(),
                    stored.fileName(),
                    stored.contentType(),
                    stored.sizeBytes(),
                    stored.checksumSha256(),
                    true,
                    new Date()
            );
        }

        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            catalogDocumentService.upsertProductDocument(
                    saved,
                    saved.getDescription(),
                    attributes,
                    metadata,
                    mediaAsset,
                    true,
                    "PRODUCT_CREATED"
            );
        }

        recordCatalogOutbox("PRODUCT_CREATED", saved, attributes);
        return saved;
    }

    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", key = "'all'"),
            @CacheEvict(value = "product", key = "#id"),
            @CacheEvict(value = "product_detail", key = "#id")
    })
    public Product updateProduct(int id, Product product, MultipartFile imageFile) throws IOException {
        return updateProduct(id, product, imageFile, null, null);
    }

    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", key = "'all'"),
            @CacheEvict(value = "product", key = "#id"),
            @CacheEvict(value = "product_detail", key = "#id")
    })
    public Product updateProduct(int id, ProductPayloadDTO payload, MultipartFile imageFile) throws IOException {
        return updateProduct(id, payload.toProductEntity(), imageFile, payload.getAttributes(), payload.getMetadata());
    }

    private Product updateProduct(
            int id,
            Product product,
            MultipartFile imageFile,
            Map<String, Object> attributes,
            Map<String, Object> metadata) throws IOException {

        Product existingProduct = repo.findById(id).orElse(null);
        if (existingProduct == null) {
            return null;
        }

        BigDecimal previousPrice = existingProduct.getPrice();

        existingProduct.setName(product.getName());
        existingProduct.setDescription(product.getDescription());
        existingProduct.setBrand(product.getBrand());
        existingProduct.setPrice(product.getPrice());
        existingProduct.setCategory(product.getCategory());
        if (product.getReleaseDate() != null) {
            existingProduct.setReleaseDate(product.getReleaseDate());
        }
        existingProduct.setStockQuantity(product.getStockQuantity());
        existingProduct.setAvailable(product.getStockQuantity() > 0);

        boolean useSeaweed = mediaStorageService != null && mediaStorageService.isEnabled();
        ProductCatalogDocument.MediaAsset newMediaAsset = null;
        List<String> keysToDeleteAfterUpload = new ArrayList<>();

        if (imageFile != null && !imageFile.isEmpty()) {
            existingProduct.setImageName(imageFile.getOriginalFilename());
            existingProduct.setImageType(imageFile.getContentType());
            if (useSeaweed) {
                if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
                    catalogDocumentService.findByProductId(id).ifPresent(doc -> {
                        if (doc.getMedia() != null) {
                            doc.getMedia().forEach(m -> keysToDeleteAfterUpload.add(m.getObjectKey()));
                        }
                    });
                }
                MediaStorageService.StoredObject stored = mediaStorageService.uploadProductImage(id, imageFile);
                newMediaAsset = new ProductCatalogDocument.MediaAsset(
                        stored.objectKey(),
                        stored.bucket(),
                        stored.fileName(),
                        stored.contentType(),
                        stored.sizeBytes(),
                        stored.checksumSha256(),
                        true,
                        new Date()
                );
                existingProduct.setImageData(null);
            } else {
                existingProduct.setImageData(imageFile.getBytes());
            }
        }

        if (existingProduct.getVersion() == null) {
            existingProduct.setVersion(0L);
        }

        Product saved = repo.save(existingProduct);

        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            catalogDocumentService.upsertProductDocument(
                    saved,
                    saved.getDescription(),
                    attributes,
                    metadata,
                    newMediaAsset,
                    newMediaAsset != null,
                    "PRODUCT_UPDATED"
            );
        }

        for (String oldKey : keysToDeleteAfterUpload) {
            mediaStorageService.deleteObject(oldKey);
        }

        boolean priceChanged = previousPrice != null && saved.getPrice() != null
                && previousPrice.compareTo(saved.getPrice()) != 0;
        recordCatalogOutbox(priceChanged ? "PRODUCT_PRICE_UPDATED" : "PRODUCT_UPDATED", saved, attributes);
        return saved;
    }

    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", key = "'all'"),
            @CacheEvict(value = "product", key = "#id"),
            @CacheEvict(value = "product_detail", key = "#id"),
            @CacheEvict(value = "product_fbt", key = "#id")
    })
    public void deleteProduct(int id) {
        List<String> keysToDelete = new ArrayList<>();
        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            catalogDocumentService.findByProductId(id).ifPresent(doc -> {
                if (doc.getMedia() != null) {
                    doc.getMedia().forEach(m -> keysToDelete.add(m.getObjectKey()));
                }
            });
        }

        repo.deleteById(id);

        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            catalogDocumentService.deleteByProductId(id);
        }
        if (mediaStorageService != null && mediaStorageService.isEnabled()) {
            keysToDelete.forEach(mediaStorageService::deleteObject);
        }

        recordCatalogOutboxDeleted(id);
    }

    private void recordCatalogOutbox(String eventType, Product product, Map<String, Object> attributes) {
        if (outboxEventRepo == null || objectMapper == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("schemaVersion", 1);
            payload.put("eventType", eventType);
            payload.put("productId", product.getId());
            payload.put("name", product.getName());
            payload.put("description", product.getDescription());
            payload.put("brand", product.getBrand());
            payload.put("category", product.getCategory());
            payload.put("price", product.getPrice());
            payload.put("available", product.isAvailable());
            payload.put("stockQuantity", product.getStockQuantity());
            payload.put("attributes", attributes != null ? attributes : Map.of());
            payload.put("occurredAt", System.currentTimeMillis());

            OutboxEvent outbox = new OutboxEvent();
            outbox.setEventId(UUID.randomUUID().toString());
            outbox.setEventType(eventType);
            outbox.setAggregateId(String.valueOf(product.getId()));
            outbox.setPayload(objectMapper.writeValueAsString(payload));
            outbox.setStatus("PENDING");
            outbox.setCreatedAt(new Date());
            outboxEventRepo.save(outbox);
        } catch (Exception e) {
            log.warn("Failed recording catalog outbox event {} for product {}: {}", eventType, product.getId(), e.getMessage());
        }
    }

    private void recordCatalogOutboxDeleted(int productId) {
        if (outboxEventRepo == null || objectMapper == null) {
            return;
        }
        try {
            Map<String, Object> payload = Map.of(
                    "schemaVersion", 1,
                    "eventType", "PRODUCT_DELETED",
                    "productId", productId,
                    "occurredAt", System.currentTimeMillis()
            );
            OutboxEvent outbox = new OutboxEvent();
            outbox.setEventId(UUID.randomUUID().toString());
            outbox.setEventType("PRODUCT_DELETED");
            outbox.setAggregateId(String.valueOf(productId));
            outbox.setPayload(objectMapper.writeValueAsString(payload));
            outbox.setStatus("PENDING");
            outbox.setCreatedAt(new Date());
            outboxEventRepo.save(outbox);
        } catch (Exception e) {
            log.warn("Failed recording PRODUCT_DELETED outbox for product {}: {}", productId, e.getMessage());
        }
    }


    public List<Product> searchProducts(String keyword) {
        return repo.searchProducts(keyword);
    }

    /**
     * Decrements product stock quantity inside an atomic transaction using JPA Optimistic Locking.
     *
     * How Optimistic Locking works here:
     * - The Product entity has an @Version field.
     * - When repo.save(product) is called, Hibernate verifies that the version in the database
     *   matches the version that was initially loaded in this transaction.
     * - If another concurrent thread updated this product in the meantime, the version numbers will
     *   differ and Hibernate executes UPDATE ... WHERE id = ? AND version = ? which updates 0 rows.
     * - Hibernate detects this and throws ObjectOptimisticLockingFailureException, preventing a lost update.
     *
     * Validations enforced:
     * 1. Product must exist (throws IllegalArgumentException).
     * 2. Requested quantity must be greater than 0 (throws IllegalArgumentException).
     * 3. Stock must be sufficient (throws IllegalStateException, never allowing negative stock).
     *
     * @param productId the ID of the product
     * @param quantity  the quantity to decrement
     * @return the updated Product entity
     * @throws IllegalArgumentException if product is missing or quantity <= 0
     * @throws IllegalStateException    if current stock is insufficient
     * @throws org.springframework.orm.ObjectOptimisticLockingFailureException if a concurrent update occurs
     */
    @org.springframework.transaction.annotation.Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", key = "'all'"),
            @CacheEvict(value = "product", key = "#productId"),
            @CacheEvict(value = "product_detail", key = "#productId")
    })
    public Product decrementStockWithOptimisticLocking(int productId, int quantity) {
        if (quantity <= 0) {
            throw new IllegalArgumentException("Quantity to decrement must be greater than 0. Received: " + quantity);
        }

        Product product = repo.findById(productId)
                .orElseThrow(() -> new IllegalArgumentException("Product not found with ID: " + productId));

        if (product.getStockQuantity() < quantity) {
            throw new IllegalStateException("Insufficient stock for product '" + product.getName()
                    + "' (ID: " + productId + "). Available: " + product.getStockQuantity()
                    + ", Requested: " + quantity);
        }

        int updatedStock = product.getStockQuantity() - quantity;
        product.setStockQuantity(updatedStock);
        product.setAvailable(updatedStock > 0);

        return repo.save(product);
    }

    /**
     * Overloaded method accepting Long productId for callers using Long identifier representations.
     */
    @org.springframework.transaction.annotation.Transactional
    @CacheEvict(value = "products", key = "'all'")
    public Product decrementStockWithOptimisticLocking(Long productId, int quantity) {
        if (productId == null) {
            throw new IllegalArgumentException("Product ID cannot be null");
        }
        return decrementStockWithOptimisticLocking(productId.intValue(), quantity);
    }
}
