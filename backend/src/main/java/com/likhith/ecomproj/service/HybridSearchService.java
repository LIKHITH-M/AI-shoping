package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.HybridSearchRequest;
import com.likhith.ecomproj.dto.HybridSearchResultDTO;
import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.ProductRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Hybrid product retrieval combining PostgreSQL FTS keyword ranking and pgvector cosine
 * semantic similarity via Reciprocal Rank Fusion (RRF), then strictly verifying constraints,
 * live prices, and inventory against authoritative PostgreSQL + MongoDB records.
 */
@Service
@Slf4j
public class HybridSearchService {

    private static final double RRF_K = 60.0;

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CatalogDocumentService catalogDocumentService;

    @Autowired
    private ProductSearchProjectionService projectionService;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired(required = false)
    private PersonalizationScoringHook personalizationScoringHook;

    /** Optional Phase 4 hook for soft personalized ranking without overriding hard constraints. */
    public interface PersonalizationScoringHook {
        double computeSoftBoost(String username, Product product, ProductCatalogDocument doc);
    }

    public List<HybridSearchResultDTO> search(HybridSearchRequest request, String username) {
        String query = request.getQuery() != null ? request.getQuery().trim() : "";
        int limit = Math.min(Math.max(request.getLimit(), 1), 50);
        int candidatePoolSize = Math.max(limit * 4, 30);

        List<Integer> keywordRankedIds = !query.isBlank()
                ? projectionService.keywordSearchIds(query, candidatePoolSize)
                : List.of();

        List<EmbeddingService.VectorMatch> semanticMatches = !query.isBlank()
                ? embeddingService.semanticSearch(query, candidatePoolSize)
                : List.of();

        Map<Integer, Integer> kwRank = new HashMap<>();
        for (int i = 0; i < keywordRankedIds.size(); i++) {
            kwRank.putIfAbsent(keywordRankedIds.get(i), i + 1);
        }

        Map<Integer, Integer> vecRank = new HashMap<>();
        Map<Integer, Double> vecSim = new HashMap<>();
        for (int i = 0; i < semanticMatches.size(); i++) {
            EmbeddingService.VectorMatch vm = semanticMatches.get(i);
            vecRank.putIfAbsent(vm.productId(), i + 1);
            vecSim.putIfAbsent(vm.productId(), vm.similarity());
        }

        Set<Integer> candidateIds = new LinkedHashSet<>();
        candidateIds.addAll(keywordRankedIds);
        semanticMatches.forEach(m -> candidateIds.add(m.productId()));

        // If query is empty or hybrid engines returned nothing (e.g. cold catalog/filter-only query),
        // fall back to full authoritative catalog scan with strict filter enforcement.
        List<Product> candidates = candidateIds.isEmpty()
                ? productRepo.findAll()
                : productRepo.findAllByIdIn(new ArrayList<>(candidateIds));

        Map<Integer, ProductCatalogDocument> docsById = new HashMap<>();
        if (catalogDocumentService != null && catalogDocumentService.isEnabled() && !candidates.isEmpty()) {
            catalogDocumentService.findByProductIds(candidates.stream().map(Product::getId).toList())
                    .forEach(d -> docsById.put(d.getProductId(), d));
        }

        List<HybridSearchResultDTO> results = new ArrayList<>();
        for (Product product : candidates) {
            ProductCatalogDocument doc = docsById.get(product.getId());
            if (!satisfiesMandatoryConstraints(product, doc, request)) {
                continue;
            }

            double kwScore = kwRank.containsKey(product.getId()) ? 1.0 / (RRF_K + kwRank.get(product.getId())) : 0.0;
            double semScore = vecRank.containsKey(product.getId()) ? 1.0 / (RRF_K + vecRank.get(product.getId())) : 0.0;
            double rrf = kwScore + semScore;

            // If pure filter query without text query, give neutral baseline score
            if (query.isBlank()) {
                rrf = 0.01;
            }

            double prefBoost = (personalizationScoringHook != null && username != null && !username.isBlank())
                    ? personalizationScoringHook.computeSoftBoost(username, product, doc)
                    : 0.0;

            double totalScore = rrf + prefBoost;
            String reason = buildReason(kwRank.containsKey(product.getId()), vecSim.get(product.getId()), prefBoost);

            results.add(new HybridSearchResultDTO(
                    ProductDetailDTO.from(product, doc),
                    totalScore,
                    kwScore,
                    vecSim.getOrDefault(product.getId(), 0.0),
                    prefBoost,
                    reason
            ));
        }

        results.sort((a, b) -> Double.compare(b.getHybridScore(), a.getHybridScore()));
        return results.stream().limit(limit).collect(Collectors.toList());
    }

    private boolean satisfiesMandatoryConstraints(Product p, ProductCatalogDocument doc, HybridSearchRequest req) {
        if (req.isOnlyAvailable() && (!p.isAvailable() || p.getStockQuantity() <= 0)) {
            return false;
        }
        if (req.getCategory() != null && !req.getCategory().isBlank()) {
            String cat = p.getCategory() != null ? p.getCategory().trim().toLowerCase(Locale.ROOT) : "";
            String wanted = req.getCategory().trim().toLowerCase(Locale.ROOT);
            if (!cat.contains(wanted) && !wanted.contains(cat)) {
                return false;
            }
        }
        if (req.getBrand() != null && !req.getBrand().isBlank()) {
            String brand = p.getBrand() != null ? p.getBrand().trim().toLowerCase(Locale.ROOT) : "";
            if (!brand.contains(req.getBrand().trim().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        BigDecimal price = p.getPrice();
        if (price == null) {
            return false;
        }
        if (req.getMinPrice() != null && price.compareTo(req.getMinPrice()) < 0) {
            return false;
        }
        if (req.getMaxPrice() != null && price.compareTo(req.getMaxPrice()) > 0) {
            return false;
        }
        if (req.getRequiredAttributes() != null && !req.getRequiredAttributes().isEmpty()) {
            Map<String, Object> attrs = doc != null && doc.getAttributes() != null ? doc.getAttributes() : Map.of();
            for (Map.Entry<String, String> entry : req.getRequiredAttributes().entrySet()) {
                if (entry.getValue() == null || entry.getValue().isBlank()) continue;
                String wantedKey = entry.getKey().trim().toLowerCase(Locale.ROOT);
                String wantedVal = entry.getValue().trim().toLowerCase(Locale.ROOT);

                boolean matched = attrs.entrySet().stream().anyMatch(ae ->
                        ae.getKey() != null && ae.getValue() != null
                                && ae.getKey().trim().toLowerCase(Locale.ROOT).contains(wantedKey)
                                && ae.getValue().toString().toLowerCase(Locale.ROOT).contains(wantedVal));
                if (!matched) {
                    // Also check description as fallback for specs when Mongo doc lacks structured key
                    String desc = (doc != null && doc.getDescription() != null ? doc.getDescription() : p.getDescription());
                    if (desc == null || !desc.toLowerCase(Locale.ROOT).contains(wantedVal)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private String buildReason(boolean hasKw, Double sim, double prefBoost) {
        List<String> parts = new ArrayList<>();
        if (hasKw) parts.add("keyword match");
        if (sim != null && sim > 0.25) parts.add(String.format(Locale.ROOT, "semantic match (%.2f)", sim));
        if (prefBoost > 0.001) parts.add("matches your preferences");
        return parts.isEmpty() ? "catalog filter match" : String.join(" + ", parts);
    }
}
