package com.likhith.ecomproj.service;

import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.ProductRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Maintains and queries the PostgreSQL Full-Text Search (FTS) catalog projection
 * (`product_search_projection` with GIN-indexed tsvector) with clean H2 fallback for unit tests.
 */
@Service
@Slf4j
public class ProductSearchProjectionService {

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CatalogDocumentService catalogDocumentService;

    @Autowired(required = false)
    private DataSource dataSource;

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    private volatile Boolean isPostgresCache = null;

    boolean isPostgres() {
        if (isPostgresCache != null) {
            return isPostgresCache;
        }
        if (dataSource == null) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            String name = conn.getMetaData().getDatabaseProductName();
            isPostgresCache = name != null && name.toLowerCase(Locale.ROOT).contains("postgresql");
        } catch (Exception e) {
            isPostgresCache = false;
        }
        return isPostgresCache;
    }

    public void upsertProjection(Product product, Map<String, Object> attributes) {
        if (!isPostgres() || jdbcTemplate == null || product == null) {
            return;
        }
        String attrsText = formatAttributesText(attributes);
        String description = product.getDescription() != null ? product.getDescription() : "";
        String brand = product.getBrand() != null ? product.getBrand() : "";
        String category = product.getCategory() != null ? product.getCategory() : "";

        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO product_search_projection
                        (product_id, name, brand, category, description, attributes_text, price, available, stock_quantity, search_tsv, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?,
                        setweight(to_tsvector('english', coalesce(?, '')), 'A') ||
                        setweight(to_tsvector('english', coalesce(?, '')), 'B') ||
                        setweight(to_tsvector('english', coalesce(?, '')), 'B') ||
                        setweight(to_tsvector('english', coalesce(?, '') || ' ' || coalesce(?, '')), 'C'),
                        CURRENT_TIMESTAMP)
                    ON CONFLICT (product_id) DO UPDATE SET
                        name = EXCLUDED.name,
                        brand = EXCLUDED.brand,
                        category = EXCLUDED.category,
                        description = EXCLUDED.description,
                        attributes_text = EXCLUDED.attributes_text,
                        price = EXCLUDED.price,
                        available = EXCLUDED.available,
                        stock_quantity = EXCLUDED.stock_quantity,
                        search_tsv = EXCLUDED.search_tsv,
                        updated_at = CURRENT_TIMESTAMP
                    """,
                    product.getId(), product.getName(), brand, category, description, attrsText,
                    product.getPrice(), product.isAvailable(), product.getStockQuantity(),
                    product.getName(), brand, category, description, attrsText
            );
        } catch (Exception e) {
            log.warn("Failed updating FTS projection for product {}: {}", product.getId(), e.getMessage());
        }
    }

    public void deleteProjection(int productId) {
        if (!isPostgres() || jdbcTemplate == null) {
            return;
        }
        try {
            jdbcTemplate.update("DELETE FROM product_search_projection WHERE product_id = ?", productId);
        } catch (Exception e) {
            log.warn("Failed deleting FTS projection for product {}: {}", productId, e.getMessage());
        }
    }

    /**
     * Performs keyword full-text retrieval returning ordered product IDs (highest rank first).
     */
    public List<Integer> keywordSearchIds(String query, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        if (isPostgres() && jdbcTemplate != null) {
            try {
                List<Integer> ftsIds = jdbcTemplate.queryForList(
                        """
                        SELECT product_id FROM product_search_projection
                        WHERE search_tsv @@ websearch_to_tsquery('english', ?)
                        ORDER BY ts_rank(search_tsv, websearch_to_tsquery('english', ?)) DESC
                        LIMIT ?
                        """,
                        Integer.class, query.trim(), query.trim(), limit
                );
                if (!ftsIds.isEmpty()) {
                    return ftsIds;
                }
            } catch (Exception e) {
                log.debug("Postgres websearch_to_tsquery fallback: {}", e.getMessage());
            }
        }

        // Token-based fallback (for H2 tests or partial-word keyword matches)
        String[] tokens = Arrays.stream(query.toLowerCase(Locale.ROOT).split("\\s+"))
                .map(String::trim)
                .filter(t -> t.length() >= 2)
                .toArray(String[]::new);
        if (tokens.length == 0) {
            return List.of();
        }

        List<Product> all = productRepo.findAll();
        Map<Integer, ProductCatalogDocument> docsByProduct = Map.of();
        if (catalogDocumentService != null && catalogDocumentService.isEnabled()) {
            docsByProduct = catalogDocumentService.findByProductIds(
                    all.stream().map(Product::getId).toList())
                    .stream()
                    .filter(d -> d.getProductId() != null)
                    .collect(Collectors.toMap(ProductCatalogDocument::getProductId, d -> d, (a, b) -> a));
        }

        Map<Integer, Integer> scores = new HashMap<>();
        for (Product p : all) {
            ProductCatalogDocument doc = docsByProduct.get(p.getId());
            StringBuilder haystack = new StringBuilder();
            haystack.append(safe(p.getName())).append(' ')
                    .append(safe(p.getBrand())).append(' ')
                    .append(safe(p.getCategory())).append(' ')
                    .append(safe(doc != null && doc.getDescription() != null ? doc.getDescription() : p.getDescription())).append(' ');
            if (doc != null && doc.getAttributes() != null) {
                haystack.append(formatAttributesText(doc.getAttributes()));
            }
            String corpus = haystack.toString().toLowerCase(Locale.ROOT);
            int hits = 0;
            for (String token : tokens) {
                if (corpus.contains(token)) {
                    hits++;
                    if (safe(p.getName()).toLowerCase(Locale.ROOT).contains(token)) {
                        hits++; // Title boost
                    }
                }
            }
            if (hits > 0) {
                scores.put(p.getId(), hits);
            }
        }

        return scores.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(limit)
                .map(Map.Entry::getKey)
                .toList();
    }

    public static String formatAttributesText(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return "";
        }
        return attributes.entrySet().stream()
                .filter(e -> e.getValue() != null)
                .map(e -> e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining(", "));
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }
}
