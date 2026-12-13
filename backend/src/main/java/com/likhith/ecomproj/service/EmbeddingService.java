package com.likhith.ecomproj.service;

import com.likhith.ecomproj.config.AiProperties;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.ProductRepo;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Generates, caches, versions, and queries product embeddings using Google Gemini (`gemini-embedding-001`)
 * and pgvector (`product_embeddings`), with in-memory cosine fallback for H2 unit/integration tests.
 */
@Service
@Slf4j
public class EmbeddingService {

    private final AiProperties aiProperties;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CatalogDocumentService catalogDocumentService;

    @Autowired
    private ProductSearchProjectionService projectionService;

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    // Fallback in-memory vector store used ONLY when running against non-PostgreSQL (e.g. H2 tests)
    private final Map<Integer, StoredVector> inMemoryVectors = new ConcurrentHashMap<>();

    public record StoredVector(int productId, String model, String version, String contentHash, float[] vector) {}

    public record VectorMatch(int productId, double similarity) {}

    public record ReindexResult(int totalEvaluated, int embedded, int skippedUnchanged, int failed) {}

    @Autowired
    public EmbeddingService(AiProperties aiProperties, ObjectProvider<EmbeddingModel> embeddingModelProvider) {
        this.aiProperties = aiProperties;
        this.embeddingModelProvider = embeddingModelProvider;
    }

    public boolean isEmbeddingProviderReady() {
        String key = aiProperties.getGemini().getApiKey();
        return aiProperties.isEnabled()
                && embeddingModelProvider.getIfAvailable() != null
                && key != null && !key.isBlank();
    }

    /**
     * Builds canonical non-sensitive embedding text from product metadata (never prices, stock, or PII).
     */
    public String buildEmbeddingText(Product product, Map<String, Object> attributes) {
        StringBuilder sb = new StringBuilder();
        sb.append("Name: ").append(nullSafe(product.getName())).append('\n');
        sb.append("Brand: ").append(nullSafe(product.getBrand())).append('\n');
        sb.append("Category: ").append(nullSafe(product.getCategory())).append('\n');
        sb.append("Description: ").append(nullSafe(product.getDescription())).append('\n');
        if (attributes != null && !attributes.isEmpty()) {
            sb.append("Specifications: ");
            attributes.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .filter(e -> e.getValue() != null)
                    .forEach(e -> sb.append(e.getKey()).append('=').append(e.getValue()).append("; "));
        }
        return sb.toString().trim();
    }

    public String computeContentHash(String embeddingText) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(embeddingText.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return String.valueOf(embeddingText.hashCode());
        }
    }

    /**
     * Incrementally embeds a product only if its descriptive content hash or embedding model version changed.
     */
    public boolean indexProductIfNeeded(int productId, boolean force) {
        Product product = productRepo.findById(productId).orElse(null);
        if (product == null) {
            deleteEmbedding(productId);
            return false;
        }

        ProductCatalogDocument doc = (catalogDocumentService != null && catalogDocumentService.isEnabled())
                ? catalogDocumentService.findByProductId(productId).orElse(null)
                : null;
        if (doc != null && doc.getDescription() != null && !doc.getDescription().isBlank()) {
            product.setDescription(doc.getDescription());
        }
        Map<String, Object> attributes = doc != null ? doc.getAttributes() : Map.of();

        projectionService.upsertProjection(product, attributes);

        if (!isEmbeddingProviderReady()) {
            return false;
        }

        String text = buildEmbeddingText(product, attributes);
        String hash = computeContentHash(text);
        String modelName = aiProperties.getGemini().getEmbeddingModel();
        String modelVersion = aiProperties.getGemini().getModelVersion();

        if (!force && isUpToDate(productId, hash, modelName, modelVersion)) {
            log.debug("Skipping embedding for product {} (contentHash & modelVersion unchanged)", productId);
            return false;
        }

        float[] vector = embedWithRetry(List.of(text)).get(0);
        saveVector(productId, modelName, modelVersion, hash, vector);
        return true;
    }

    public ReindexResult reindexBatch(List<Integer> productIds, boolean force) {
        if (productIds == null || productIds.isEmpty()) {
            return new ReindexResult(0, 0, 0, 0);
        }
        if (!isEmbeddingProviderReady()) {
            productIds.forEach(id -> productRepo.findById(id).ifPresent(p -> projectionService.upsertProjection(p, Map.of())));
            return new ReindexResult(productIds.size(), 0, productIds.size(), 0);
        }

        String modelName = aiProperties.getGemini().getEmbeddingModel();
        String modelVersion = aiProperties.getGemini().getModelVersion();
        int batchSize = Math.max(1, aiProperties.getGemini().getBatchSize());

        List<Product> products = productRepo.findAllByIdIn(productIds);
        Map<Integer, ProductCatalogDocument> docs = new HashMap<>();
        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            catalogDocumentService.findByProductIds(productIds).forEach(d -> docs.put(d.getProductId(), d));
        }

        record PendingItem(int productId, String text, String hash) {}
        List<PendingItem> toEmbed = new ArrayList<>();
        AtomicInteger skipped = new AtomicInteger(0);
        AtomicInteger embedded = new AtomicInteger(0);
        AtomicInteger failed = new AtomicInteger(0);

        for (Product p : products) {
            ProductCatalogDocument doc = docs.get(p.getId());
            if (doc != null && doc.getDescription() != null) {
                p.setDescription(doc.getDescription());
            }
            Map<String, Object> attrs = doc != null ? doc.getAttributes() : Map.of();
            projectionService.upsertProjection(p, attrs);

            String text = buildEmbeddingText(p, attrs);
            String hash = computeContentHash(text);
            if (!force && isUpToDate(p.getId(), hash, modelName, modelVersion)) {
                skipped.incrementAndGet();
            } else {
                toEmbed.add(new PendingItem(p.getId(), text, hash));
            }
        }

        for (int i = 0; i < toEmbed.size(); i += batchSize) {
            List<PendingItem> chunk = toEmbed.subList(i, Math.min(i + batchSize, toEmbed.size()));
            try {
                List<float[]> vectors = embedWithRetry(chunk.stream().map(PendingItem::text).toList());
                for (int j = 0; j < chunk.size(); j++) {
                    PendingItem item = chunk.get(j);
                    saveVector(item.productId(), modelName, modelVersion, item.hash(), vectors.get(j));
                    embedded.incrementAndGet();
                }
            } catch (Exception e) {
                log.warn("Batch embedding chunk failed: {}", e.getMessage());
                failed.addAndGet(chunk.size());
            }
        }

        return new ReindexResult(products.size(), embedded.get(), skipped.get(), failed.get());
    }

    public ReindexResult fullReindex(boolean force) {
        List<Integer> allIds = productRepo.findAll().stream().map(Product::getId).toList();
        return reindexBatch(allIds, force);
    }

    public void deleteEmbedding(int productId) {
        inMemoryVectors.remove(productId);
        projectionService.deleteProjection(productId);
        if (projectionService.isPostgres() && jdbcTemplate != null) {
            try {
                jdbcTemplate.update("DELETE FROM product_embeddings WHERE product_id = ?", productId);
            } catch (Exception e) {
                log.warn("Failed deleting embedding for product {}: {}", productId, e.getMessage());
            }
        }
    }

    /**
     * Embeds a search query (cached in Redis for 30 min) and returns top-K similar product matches.
     */
    public List<VectorMatch> semanticSearch(String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        float[] queryVector = embedQueryWithCache(query.trim());
        if (queryVector == null) {
            return List.of();
        }
        return searchByVector(queryVector, topK);
    }

    public List<VectorMatch> searchByVector(float[] queryVector, int topK) {
        if (queryVector == null || queryVector.length == 0) {
            return List.of();
        }
        String modelName = aiProperties.getGemini().getEmbeddingModel();
        String modelVersion = aiProperties.getGemini().getModelVersion();

        if (projectionService.isPostgres() && jdbcTemplate != null) {
            try {
                String vectorLiteral = toPgVectorLiteral(queryVector);
                return jdbcTemplate.query(
                        """
                        SELECT pe.product_id, (1.0 - (pe.embedding <=> ?::vector)) AS similarity
                        FROM product_embeddings pe
                        JOIN product p ON p.id = pe.product_id
                        WHERE pe.embedding_model = ? AND pe.model_version = ? AND p.available = true AND p.stock_quantity > 0
                        ORDER BY pe.embedding <=> ?::vector
                        LIMIT ?
                        """,
                        (rs, rowNum) -> new VectorMatch(rs.getInt("product_id"), rs.getDouble("similarity")),
                        vectorLiteral, modelName, modelVersion, vectorLiteral, topK
                );
            } catch (Exception e) {
                log.warn("pgvector search failed, returning empty semantic results: {}", e.getMessage());
                return List.of();
            }
        }

        // In-memory cosine similarity fallback for H2 unit/integration tests
        return inMemoryVectors.values().stream()
                .filter(v -> modelName.equals(v.model()) && modelVersion.equals(v.version()))
                .map(v -> new VectorMatch(v.productId(), cosineSimilarity(queryVector, v.vector())))
                .sorted((a, b) -> Double.compare(b.similarity(), a.similarity()))
                .limit(topK)
                .toList();
    }

    /** Package-private helper for unit tests to populate in-memory vectors without live Gemini calls. */
    void putInMemoryVector(int productId, float[] vector, String contentHash) {
        inMemoryVectors.put(productId, new StoredVector(
                productId,
                aiProperties.getGemini().getEmbeddingModel(),
                aiProperties.getGemini().getModelVersion(),
                contentHash,
                vector
        ));
    }

    /** Package-private helper for tests to isolate in-memory vector state between test classes. */
    void clearInMemoryVectors() {
        inMemoryVectors.clear();
    }

    private float[] embedQueryWithCache(String query) {
        String cacheKey = "query_emb::" + aiProperties.getGemini().getModelVersion() + "::" + computeContentHash(query);
        if (redisTemplate != null) {
            try {
                Object cached = redisTemplate.opsForValue().get(cacheKey);
                if (cached instanceof List<?> list && !list.isEmpty()) {
                    float[] arr = new float[list.size()];
                    for (int i = 0; i < list.size(); i++) {
                        arr[i] = ((Number) list.get(i)).floatValue();
                    }
                    return arr;
                }
            } catch (Exception e) {
                log.debug("Redis query embedding cache miss/fallback: {}", e.getMessage());
            }
        }

        if (!isEmbeddingProviderReady()) {
            return null;
        }

        try {
            float[] vector = embedWithRetry(List.of(query)).get(0);
            if (redisTemplate != null && vector != null) {
                try {
                    List<Float> boxed = new ArrayList<>(vector.length);
                    for (float f : vector) boxed.add(f);
                    redisTemplate.opsForValue().set(cacheKey, boxed, Duration.ofMinutes(30));
                } catch (Exception ignored) {
                }
            }
            return vector;
        } catch (Exception e) {
            log.warn("Failed generating query embedding via Gemini: {}", e.getMessage());
            return null;
        }
    }

    private List<float[]> embedWithRetry(List<String> texts) {
        EmbeddingModel model = embeddingModelProvider.getIfAvailable();
        if (model == null) {
            throw new IllegalStateException("EmbeddingModel is not configured");
        }

        Timer.Sample sample = meterRegistry != null ? Timer.start(meterRegistry) : null;
        int maxRetries = Math.max(0, aiProperties.getMaxRetries());
        long backoffMs = Math.max(200, aiProperties.getInitialBackoffMs());
        Exception lastEx = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                EmbeddingResponse response = model.embedForResponse(texts);
                List<float[]> vectors = response.getResults().stream()
                        .map(r -> normalizeDimensions(r.getOutput(), aiProperties.getGemini().getDimensions()))
                        .toList();
                if (sample != null && meterRegistry != null) {
                    sample.stop(meterRegistry.timer("ai.embedding.latency", "status", "success"));
                }
                return vectors;
            } catch (Exception ex) {
                lastEx = ex;
                boolean rateLimited = ex.getMessage() != null && ex.getMessage().contains("429");
                if (attempt < maxRetries) {
                    long sleepMs = backoffMs * (1L << attempt) * (rateLimited ? 2L : 1L);
                    log.warn("Embedding attempt {}/{} failed (429={}): {}. Retrying in {}ms",
                            attempt + 1, maxRetries + 1, rateLimited, ex.getMessage(), sleepMs);
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        if (sample != null && meterRegistry != null) {
            sample.stop(meterRegistry.timer("ai.embedding.latency", "status", "error"));
            meterRegistry.counter("ai.embedding.failures").increment();
        }
        throw new RuntimeException("Embedding generation failed after retries: " +
                (lastEx != null ? lastEx.getMessage() : "unknown"), lastEx);
    }

    private float[] normalizeDimensions(float[] raw, int targetDims) {
        if (raw == null || raw.length == targetDims) {
            return raw;
        }
        float[] sliced = Arrays.copyOf(raw, Math.min(raw.length, targetDims));
        double norm = 0.0;
        for (float v : sliced) norm += v * v;
        norm = Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < sliced.length; i++) sliced[i] = (float) (sliced[i] / norm);
        }
        return sliced;
    }

    private boolean isUpToDate(int productId, String contentHash, String modelName, String modelVersion) {
        if (projectionService.isPostgres() && jdbcTemplate != null) {
            try {
                Integer count = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM product_embeddings WHERE product_id = ? AND content_hash = ? AND embedding_model = ? AND model_version = ?",
                        Integer.class, productId, contentHash, modelName, modelVersion
                );
                return count != null && count > 0;
            } catch (Exception e) {
                return false;
            }
        }
        StoredVector existing = inMemoryVectors.get(productId);
        return existing != null
                && contentHash.equals(existing.contentHash())
                && modelName.equals(existing.model())
                && modelVersion.equals(existing.version());
    }

    private void saveVector(int productId, String modelName, String modelVersion, String contentHash, float[] vector) {
        inMemoryVectors.put(productId, new StoredVector(productId, modelName, modelVersion, contentHash, vector));
        if (projectionService.isPostgres() && jdbcTemplate != null) {
            String literal = toPgVectorLiteral(vector);
            jdbcTemplate.update(
                    """
                    INSERT INTO product_embeddings (product_id, embedding_model, model_version, content_hash, embedding, updated_at)
                    VALUES (?, ?, ?, ?, ?::vector, CURRENT_TIMESTAMP)
                    ON CONFLICT (product_id) DO UPDATE SET
                        embedding_model = EXCLUDED.embedding_model,
                        model_version = EXCLUDED.model_version,
                        content_hash = EXCLUDED.content_hash,
                        embedding = EXCLUDED.embedding,
                        updated_at = CURRENT_TIMESTAMP
                    """,
                    productId, modelName, modelVersion, contentHash, literal
            );
        }
    }

    static String toPgVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) return 0.0;
        int len = Math.min(a.length, b.length);
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < len; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0 || normB == 0) return 0.0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
