package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.HybridSearchRequest;
import com.likhith.ecomproj.dto.HybridSearchResultDTO;
import com.likhith.ecomproj.dto.ProductDetailDTO;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;

/**
 * Deterministic budget-constrained bundle and cart optimizer.
 * Respects maximum budget, mandatory categories/specifications, live prices, and available inventory.
 * Never delegates financial calculations to an LLM.
 */
@Service
public class BudgetOptimizationService {

    @Autowired
    private HybridSearchService hybridSearchService;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BundleItem {
        private ProductDetailDTO product;
        private int quantity;
        private BigDecimal lineTotal;
        private String categorySlot;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BundleOptimizationResult {
        private boolean feasible;
        private BigDecimal maxBudget;
        private BigDecimal totalCost;
        private BigDecimal remainingBudget;
        private List<BundleItem> selectedItems = new ArrayList<>();
        private List<String> unsatisfiedRequirements = new ArrayList<>();
        private String explanation;
    }

    /**
     * Finds a deterministic high-utility product bundle within maxBudget across requested categories.
     * Uses dynamic programming / exact search over top candidates per category slot to strictly
     * guarantee: totalCost <= maxBudget, zero duplicate products, and live stock availability.
     */
    public BundleOptimizationResult optimizeBundle(
            BigDecimal maxBudget,
            List<String> requiredCategories,
            String queryHint,
            String username) {

        if (maxBudget == null || maxBudget.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Budget must be greater than zero");
        }
        List<String> categories = (requiredCategories == null || requiredCategories.isEmpty())
                ? List.of("")
                : requiredCategories.stream().filter(c -> c != null && !c.isBlank()).distinct().toList();

        if (categories.isEmpty()) {
            categories = List.of("");
        }

        List<List<HybridSearchResultDTO>> slotCandidates = new ArrayList<>();
        List<String> missingCategories = new ArrayList<>();

        for (String cat : categories) {
            HybridSearchRequest req = new HybridSearchRequest();
            req.setQuery(cat.isBlank() ? (queryHint != null ? queryHint : "") : (queryHint != null && !queryHint.isBlank() ? cat + " " + queryHint : cat));
            req.setCategory(cat.isBlank() ? null : cat);
            req.setMaxPrice(maxBudget);
            req.setOnlyAvailable(true);
            req.setLimit(8);

            List<HybridSearchResultDTO> candidates = hybridSearchService.search(req, username);
            if (candidates.isEmpty()) {
                missingCategories.add(cat.isBlank() ? "matching products" : cat);
            } else {
                slotCandidates.add(candidates);
            }
        }

        if (!missingCategories.isEmpty()) {
            return new BundleOptimizationResult(
                    false, maxBudget, BigDecimal.ZERO, maxBudget, List.of(), missingCategories,
                    "Could not find available products within ₹" + maxBudget + " for: " + String.join(", ", missingCategories)
            );
        }

        // Exact backtracking search with pruning over slot candidates (<= 5 slots x 8 candidates)
        BestBundleTracker best = new BestBundleTracker();
        searchBestBundle(slotCandidates, 0, maxBudget, BigDecimal.ZERO, 0.0, new ArrayList<>(), new HashSet<>(), categories, best);

        if (best.items.isEmpty()) {
            return new BundleOptimizationResult(
                    false, maxBudget, BigDecimal.ZERO, maxBudget, List.of(),
                    List.of("Combined cost exceeds budget ₹" + maxBudget),
                    "No valid combination across all required categories fits within ₹" + maxBudget + "."
            );
        }

        BigDecimal remaining = maxBudget.subtract(best.cost);
        return new BundleOptimizationResult(
                true, maxBudget, best.cost, remaining, best.items, List.of(),
                "Selected " + best.items.size() + " available item(s) totaling ₹" + best.cost
                        + " (₹" + remaining + " under your ₹" + maxBudget + " budget)."
        );
    }

    private static class BestBundleTracker {
        List<BundleItem> items = List.of();
        BigDecimal cost = BigDecimal.ZERO;
        double score = -1.0;
    }

    private void searchBestBundle(
            List<List<HybridSearchResultDTO>> slots,
            int idx,
            BigDecimal maxBudget,
            BigDecimal currentCost,
            double currentScore,
            List<BundleItem> currentItems,
            Set<Integer> usedIds,
            List<String> slotLabels,
            BestBundleTracker best) {

        if (idx == slots.size()) {
            // Prefer higher relevance+quality utilization within budget
            double finalScore = currentScore + (currentCost.doubleValue() / Math.max(1.0, maxBudget.doubleValue())) * 0.05;
            if (finalScore > best.score) {
                best.score = finalScore;
                best.cost = currentCost;
                best.items = new ArrayList<>(currentItems);
            }
            return;
        }

        for (HybridSearchResultDTO cand : slots.get(idx)) {
            ProductDetailDTO p = cand.getProduct();
            if (usedIds.contains(p.getId()) || p.getPrice() == null || p.getStockQuantity() < 1) {
                continue;
            }
            BigDecimal nextCost = currentCost.add(p.getPrice());
            if (nextCost.compareTo(maxBudget) > 0) {
                continue;
            }
            usedIds.add(p.getId());
            currentItems.add(new BundleItem(p, 1, p.getPrice(), slotLabels.get(idx)));
            searchBestBundle(slots, idx + 1, maxBudget, nextCost,
                    currentScore + Math.max(0.01, cand.getHybridScore()), currentItems, usedIds, slotLabels, best);
            currentItems.remove(currentItems.size() - 1);
            usedIds.remove(p.getId());
        }
    }
}
