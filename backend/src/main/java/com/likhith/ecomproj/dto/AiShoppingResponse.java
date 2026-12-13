package com.likhith.ecomproj.dto;

import com.likhith.ecomproj.service.BudgetOptimizationService;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.*;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AiShoppingResponse {

    private String conversationId;
    private String assistantMessage;
    private String modelUsed;
    private boolean degradedFallback;
    private List<ProductDetailDTO> recommendedProducts = new ArrayList<>();
    private ComparisonMatrix comparison;
    private BudgetOptimizationService.BundleOptimizationResult bundlePlan;
    private List<PendingCartAction> pendingCartActions = new ArrayList<>();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ComparisonMatrix {
        private List<ProductDetailDTO> products = new ArrayList<>();
        private List<String> attributeKeys = new ArrayList<>();
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PendingCartAction {
        private int productId;
        private String productName;
        private BigDecimal unitPrice;
        private int quantity;
        private boolean requiresConfirmation = true;
    }
}
