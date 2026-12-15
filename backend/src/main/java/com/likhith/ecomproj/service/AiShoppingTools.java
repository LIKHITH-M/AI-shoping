package com.likhith.ecomproj.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.dto.*;
import com.likhith.ecomproj.model.CartItem;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.ProductRepo;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * Controlled Spring AI tool suite.
 * Security & Integrity Guarantees:
 * - Customer identity is bound strictly to the authenticated SecurityContext (never LLM-supplied).
 * - Never executes raw SQL or MongoDB queries from LLM inputs.
 * - Never mutates cart without explicit user confirmation (emits PendingCartAction instead).
 * - Never initiates payments or checkout.
 */
@Component
@Slf4j
public class AiShoppingTools {

    @Autowired
    private HybridSearchService hybridSearchService;

    @Autowired
    private ProductService productService;

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private OrderService orderService;

    @Autowired
    private CartService cartService;

    @Autowired
    private BudgetOptimizationService budgetOptimizationService;

    @Autowired(required = false)
    private UserPreferenceFacade userPreferenceFacade;

    @Autowired
    private ObjectMapper objectMapper;

    public interface UserPreferenceFacade {
        Map<String, Object> getSafePreferencesForUser(String username);
    }

    @Getter
    public static class ToolSession {
        private final String username;
        private final Map<Integer, ProductDetailDTO> products = new LinkedHashMap<>();
        private AiShoppingResponse.ComparisonMatrix comparison;
        private BudgetOptimizationService.BundleOptimizationResult bundlePlan;
        private final List<AiShoppingResponse.PendingCartAction> pendingCartActions = new ArrayList<>();

        public ToolSession(String username) {
            this.username = username;
        }
    }

    private static final ThreadLocal<ToolSession> SESSION = new ThreadLocal<>();

    public void beginSession(String username) {
        SESSION.set(new ToolSession(username));
    }

    public ToolSession endSession() {
        ToolSession s = SESSION.get();
        SESSION.remove();
        return s;
    }

    private ToolSession requireSession() {
        ToolSession s = SESSION.get();
        if (s == null || s.getUsername() == null || s.getUsername().isBlank()) {
            throw new SecurityException("AI tool invoked without authenticated user session");
        }
        return s;
    }

    @Tool(description = "Search in-stock products with optional category, brand, maxBudget (INR), and limit.")
    public String searchProducts(
            @ToolParam(description = "Search keywords, e.g. 'programming laptop'") String query,
            @ToolParam(description = "Optional category, e.g. 'Laptops', 'Headphones'", required = false) String category,
            @ToolParam(description = "Optional brand", required = false) String brand,
            @ToolParam(description = "Optional max price in INR", required = false) BigDecimal maxBudget,
            @ToolParam(description = "Optional JSON specs filter", required = false) String requiredSpecsJson,
            @ToolParam(description = "Max results (1-6)", required = false) Integer limit) {

        ToolSession session = requireSession();
        HybridSearchRequest req = new HybridSearchRequest();
        req.setQuery(query != null ? query.trim() : "");
        req.setCategory(category);
        req.setBrand(brand);
        if (maxBudget != null && maxBudget.compareTo(BigDecimal.ZERO) > 0) {
            req.setMaxPrice(maxBudget);
        }
        if (requiredSpecsJson != null && !requiredSpecsJson.isBlank()) {
            try {
                Map<String, String> attrs = objectMapper.readValue(requiredSpecsJson, new TypeReference<>() {});
                req.setRequiredAttributes(attrs);
            } catch (Exception e) {
                log.debug("Ignoring invalid requiredSpecsJson from tool call: {}", e.getMessage());
            }
        }
        req.setOnlyAvailable(true);
        req.setLimit(limit != null ? Math.min(Math.max(limit, 1), 10) : 5);

        List<HybridSearchResultDTO> hits = hybridSearchService.search(req, session.getUsername());
        if (hits.isEmpty()) {
            return "<catalog_data>No matching in-stock products found for the requested constraints.</catalog_data>";
        }

        List<Map<String, Object>> safeRows = new ArrayList<>();
        for (HybridSearchResultDTO hit : hits) {
            ProductDetailDTO p = hit.getProduct();
            session.getProducts().put(p.getId(), p);
            safeRows.add(toSafeCatalogRow(p, hit.getMatchReason()));
        }
        return wrapCatalogJson(safeRows);
    }

    @Tool(description = "Get verified details, live price, stock availability, and specifications for a single productId.")
    public String getProductDetails(@ToolParam(description = "Positive integer product ID") int productId) {
        ToolSession session = requireSession();
        if (productId <= 0) {
            throw new IllegalArgumentException("productId must be positive");
        }
        ProductDetailDTO detail = productService.getProductDetail(productId);
        if (detail == null) {
            return "<catalog_data>Product ID " + productId + " does not exist.</catalog_data>";
        }
        session.getProducts().put(detail.getId(), detail);
        return wrapCatalogJson(toSafeCatalogRow(detail, "authoritative catalog lookup"));
    }

    @Tool(description = "Get the current authenticated customer's recent purchased product categories, brands, and items to personalize recommendations.")
    public String getOrderHistory(@ToolParam(description = "Maximum recent orders to inspect (1-10)", required = false) Integer limit) {
        ToolSession session = requireSession();
        int max = limit != null ? Math.min(Math.max(limit, 1), 10) : 5;
        List<OrderResponseDTO> orders = orderService.getOrdersDTOByUsername(session.getUsername());
        if (orders.isEmpty()) {
            return "<customer_history>No previous orders found for this customer.</customer_history>";
        }
        // Strip PII (emails, paymentIds) before passing to LLM
        List<Map<String, Object>> sanitized = orders.stream()
                .sorted((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()))
                .limit(max)
                .map(o -> Map.<String, Object>of(
                        "totalAmount", o.getTotalAmount(),
                        "status", o.getStatus().name(),
                        "createdAt", o.getCreatedAt().toString(),
                        "itemsJson", o.getOrderItems() != null ? o.getOrderItems() : "[]"
                ))
                .toList();
        return wrapCatalogJson(sanitized);
    }

    @Tool(description = "Get the current authenticated customer's learned soft preference profile (preferred categories, brands, budget range, recent interests).")
    public String getUserPreferences() {
        ToolSession session = requireSession();
        if (userPreferenceFacade == null) {
            return "<customer_preferences>No stored preference profile yet (cold-start customer).</customer_preferences>";
        }
        return wrapCatalogJson(userPreferenceFacade.getSafePreferencesForUser(session.getUsername()));
    }

    @Tool(description = "Compare 2 to 5 products side by side by their integer product IDs, returning verified prices, stock, and specifications.")
    public String compareProducts(@ToolParam(description = "List of 2 to 5 positive integer product IDs") List<Integer> productIds) {
        ToolSession session = requireSession();
        if (productIds == null || productIds.size() < 2 || productIds.size() > 5) {
            throw new IllegalArgumentException("Provide between 2 and 5 product IDs to compare");
        }
        List<ProductDetailDTO> compared = new ArrayList<>();
        Set<String> attrKeys = new LinkedHashSet<>();
        for (Integer id : productIds) {
            if (id == null || id <= 0) {
                throw new IllegalArgumentException("All productIds must be positive");
            }
            ProductDetailDTO detail = productService.getProductDetail(id);
            if (detail != null) {
                compared.add(detail);
                session.getProducts().put(detail.getId(), detail);
                if (detail.getAttributes() != null) {
                    attrKeys.addAll(detail.getAttributes().keySet());
                }
            }
        }
        if (compared.size() < 2) {
            return "<catalog_data>Not enough valid products found to compare.</catalog_data>";
        }
        session.comparison = new AiShoppingResponse.ComparisonMatrix(compared, new ArrayList<>(attrKeys));
        return wrapCatalogJson(compared.stream().map(p -> toSafeCatalogRow(p, "comparison")).toList());
    }

    @Tool(description = "Verify live stock availability and current price for a productId and requested quantity.")
    public String checkAvailability(
            @ToolParam(description = "Positive product ID") int productId,
            @ToolParam(description = "Requested quantity (1-20)", required = false) Integer quantity) {
        requireSession();
        if (productId <= 0) {
            throw new IllegalArgumentException("productId must be positive");
        }
        int qty = quantity != null ? Math.min(Math.max(quantity, 1), 20) : 1;
        Product product = productRepo.findById(productId).orElse(null);
        if (product == null) {
            return "<catalog_data>Product ID " + productId + " not found.</catalog_data>";
        }
        boolean canFulfill = product.isAvailable() && product.getStockQuantity() >= qty;
        return wrapCatalogJson(Map.of(
                "productId", product.getId(),
                "name", product.getName(),
                "price", product.getPrice(),
                "available", product.isAvailable(),
                "stockQuantity", product.getStockQuantity(),
                "requestedQuantity", qty,
                "canFulfill", canFulfill
        ));
    }

    @Tool(description = "View the current authenticated customer's active shopping cart items.")
    public String getCart() {
        ToolSession session = requireSession();
        List<CartItem> items = cartService.getCartItems(session.getUsername());
        if (items.isEmpty()) {
            return "<customer_cart>Shopping cart is currently empty.</customer_cart>";
        }
        List<Map<String, Object>> rows = items.stream()
                .map(i -> Map.<String, Object>of(
                        "productId", i.getProductId(),
                        "productName", i.getProductName(),
                        "brand", i.getBrand() != null ? i.getBrand() : "",
                        "unitPrice", i.getPrice(),
                        "quantity", i.getQuantity(),
                        "stockQuantity", i.getStockQuantity()
                ))
                .toList();
        return wrapCatalogJson(rows);
    }

    @Tool(description = "Prepare a validated Add-to-Cart confirmation proposal for a productId and quantity. Does NOT modify the cart until the customer confirms in the UI.")
    public String addToCart(
            @ToolParam(description = "Positive product ID to propose adding") int productId,
            @ToolParam(description = "Quantity to add (1-10)", required = false) Integer quantity) {
        ToolSession session = requireSession();
        if (productId <= 0) {
            throw new IllegalArgumentException("productId must be positive");
        }
        int qty = quantity != null ? Math.min(Math.max(quantity, 1), 10) : 1;
        ProductDetailDTO detail = productService.getProductDetail(productId);
        if (detail == null) {
            return "<catalog_data>Cannot add unknown product ID " + productId + ".</catalog_data>";
        }
        if (!detail.isAvailable() || detail.getStockQuantity() < qty) {
            return "<catalog_data>Insufficient stock for " + detail.getName() + " (available: " + detail.getStockQuantity() + ").</catalog_data>";
        }
        session.getProducts().put(detail.getId(), detail);
        session.getPendingCartActions().add(new AiShoppingResponse.PendingCartAction(
                detail.getId(), detail.getName(), detail.getPrice(), qty, true
        ));
        return wrapCatalogJson(Map.of(
                "status", "CONFIRMATION_REQUIRED",
                "productId", detail.getId(),
                "productName", detail.getName(),
                "unitPrice", detail.getPrice(),
                "quantity", qty,
                "message", "Prepared confirmation card for the customer to approve adding to cart."
        ));
    }

    @Tool(description = "Deterministically optimize a multi-item bundle within a strict maxBudget (INR) across requiredCategoriesCsv (comma-separated categories, e.g. 'Keyboard,Mouse,Headphone').")
    public String optimizeShoppingCart(
            @ToolParam(description = "Maximum total budget in INR") BigDecimal maxBudget,
            @ToolParam(description = "Comma-separated required categories, e.g. 'Keyboards,Mouse,Headphones'") String requiredCategoriesCsv,
            @ToolParam(description = "Optional usage hint such as 'programming desk setup'", required = false) String queryHint) {

        ToolSession session = requireSession();
        if (maxBudget == null || maxBudget.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("maxBudget must be positive");
        }
        List<String> categories = requiredCategoriesCsv == null || requiredCategoriesCsv.isBlank()
                ? List.of("")
                : Arrays.stream(requiredCategoriesCsv.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .limit(5)
                        .toList();

        BudgetOptimizationService.BundleOptimizationResult result = budgetOptimizationService.optimizeBundle(
                maxBudget, categories, queryHint, session.getUsername());
        session.bundlePlan = result;
        for (BudgetOptimizationService.BundleItem bi : result.getSelectedItems()) {
            session.getProducts().put(bi.getProduct().getId(), bi.getProduct());
        }
        return wrapCatalogJson(result);
    }

    private Map<String, Object> toSafeCatalogRow(ProductDetailDTO p, String reason) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("productId", p.getId());
        row.put("name", p.getName());
        row.put("brand", p.getBrand());
        row.put("category", p.getCategory());
        row.put("priceInr", p.getPrice());
        row.put("available", p.isAvailable());
        row.put("stockQuantity", p.getStockQuantity());
        String desc = p.getDescription();
        if (desc != null && desc.length() > 120) {
            desc = desc.substring(0, 117) + "...";
        }
        row.put("description", desc);
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (p.getAttributes() != null) {
            p.getAttributes().entrySet().stream().limit(5).forEach(e -> attrs.put(e.getKey(), e.getValue()));
        }
        row.put("attributes", attrs);
        row.put("matchReason", reason);
        return row;
    }

    private String wrapCatalogJson(Object data) {
        try {
            return "<catalog_data>\n" + objectMapper.writeValueAsString(data) + "\n</catalog_data>";
        } catch (Exception e) {
            return "<catalog_data>[]</catalog_data>";
        }
    }
}
