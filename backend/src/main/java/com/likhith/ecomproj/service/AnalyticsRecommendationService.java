package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.FrequentlyBoughtTogetherDTO;
import com.likhith.ecomproj.dto.ProductSummaryDTO;
import com.likhith.ecomproj.model.AnalyticsProductPair;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.AnalyticsProductPairRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Serves "Frequently Bought Together" product bundles populated by the PySpark batch ETL job,
 * cached in Redis with a same-category cold-start fallback when analytics pairs are not yet synced.
 */
@Service
public class AnalyticsRecommendationService {

    @Autowired
    private AnalyticsProductPairRepo pairRepo;

    @Autowired
    private ProductRepo productRepo;

    @Cacheable(value = "product_fbt", key = "#productId + '-' + #limit")
    public FrequentlyBoughtTogetherDTO getFrequentlyBoughtTogether(int productId, int limit) {
        int max = Math.min(Math.max(limit, 1), 8);
        List<AnalyticsProductPair> pairs = pairRepo.findByProductIdOrderByConfidenceDescLiftDesc(productId);

        if (!pairs.isEmpty()) {
            List<Integer> candidateIds = pairs.stream()
                    .map(AnalyticsProductPair::getRecommendedProductId)
                    .filter(rid -> rid != productId)
                    .distinct()
                    .limit(max * 2L)
                    .collect(Collectors.toCollection(ArrayList::new));

            Map<Integer, Product> byId = productRepo.findAllByIdIn(candidateIds).stream()
                    .filter(Product::isAvailable)
                    .collect(Collectors.toMap(Product::getId, Function.identity(), (a, b) -> a));

            List<ProductSummaryDTO> items = new ArrayList<>();
            for (Integer cid : candidateIds) {
                Product p = byId.get(cid);
                if (p != null) {
                    items.add(toSummary(p));
                    if (items.size() >= max) {
                        break;
                    }
                }
            }
            if (!items.isEmpty()) {
                return new FrequentlyBoughtTogetherDTO(productId, pairs.get(0).getSource(), items);
            }
        }

        // Cold-start fallback: recommend available products in the same category
        Product anchor = productRepo.findById(productId).orElse(null);
        String anchorCat = anchor != null ? anchor.getCategory() : null;
        List<ProductSummaryDTO> fallback = productRepo.findAllSummary().stream()
                .filter(p -> p.isAvailable() && p.getId() != productId)
                .filter(p -> anchorCat == null || anchorCat.equalsIgnoreCase(p.getCategory()))
                .limit(max)
                .collect(Collectors.toCollection(ArrayList::new));

        return new FrequentlyBoughtTogetherDTO(productId, "category-fallback", fallback);
    }

    private ProductSummaryDTO toSummary(Product p) {
        return new ProductSummaryDTO(
                p.getId(),
                p.getName(),
                p.getDescription(),
                p.getBrand(),
                p.getPrice(),
                p.getCategory(),
                p.getReleaseDate(),
                p.isAvailable(),
                p.getStockQuantity(),
                p.getImageName(),
                p.getImageType()
        );
    }
}
