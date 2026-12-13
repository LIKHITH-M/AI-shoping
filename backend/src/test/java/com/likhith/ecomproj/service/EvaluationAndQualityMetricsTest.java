package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.AiChatRequest;
import com.likhith.ecomproj.dto.AiShoppingResponse;
import com.likhith.ecomproj.dto.HybridSearchRequest;
import com.likhith.ecomproj.dto.HybridSearchResultDTO;
import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.ProductRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Quantitative evaluation harness measuring Precision@K, NDCG@K, Budget Violation Rate,
 * Unsupported Product Claim Rate, and response latency across curated retrieval scenarios.
 */
@SpringBootTest
@ActiveProfiles("test")
class EvaluationAndQualityMetricsTest {

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private HybridSearchService hybridSearchService;

    @Autowired
    private AiShoppingService aiShoppingService;

    private final List<Product> catalog = new ArrayList<>();

    @BeforeEach
    void setUp() {
        embeddingService.clearInMemoryVectors();
        productRepo.deleteAll();
        catalog.clear();

        Product p1 = add("ThinkPad E14 Coding Laptop", "Lenovo", "Laptop", "16GB RAM Ryzen 7 programming laptop", "57990", 6, true);
        Product p2 = add("ASUS Vivobook Dev Edition", "ASUS", "Laptop", "16GB RAM OLED laptop for software development", "54990", 8, true);
        Product p3 = add("MacBook Pro 16", "Apple", "Laptop", "32GB RAM M3 Pro programming workstation", "219000", 2, true);
        Product p4 = add("Keychron K8 Mechanical Keyboard", "Keychron", "Keyboards", "Tactile hot-swap keyboard for long coding sessions", "7499", 12, true);
        Product p5 = add("Logitech Ergonomic Mouse", "Logitech", "Mouse", "Vertical wireless coding mouse", "2400", 15, true);
        Product p6 = add("Sony WH-1000XM5 Headphones", "Sony", "Headphone", "Noise cancelling headphones for focus", "24990", 5, true);
        Product p7 = add("Cotton Casual Shirt", "FabIndia", "Clothing", "Regular fit blue cotton shirt", "1499", 20, true);

        catalog.addAll(List.of(p1, p2, p3, p4, p5, p6, p7));

        // Seed semantic unit vectors (simulating Gemini 768d embeddings)
        embeddingService.putInMemoryVector(p1.getId(), new float[]{0.96f, 0.15f, 0.05f, 0.0f}, "e1");
        embeddingService.putInMemoryVector(p2.getId(), new float[]{0.94f, 0.18f, 0.05f, 0.0f}, "e2");
        embeddingService.putInMemoryVector(p3.getId(), new float[]{0.92f, 0.20f, 0.05f, 0.0f}, "e3");
        embeddingService.putInMemoryVector(p4.getId(), new float[]{0.15f, 0.95f, 0.10f, 0.0f}, "e4");
        embeddingService.putInMemoryVector(p5.getId(), new float[]{0.10f, 0.90f, 0.20f, 0.0f}, "e5");
        embeddingService.putInMemoryVector(p6.getId(), new float[]{0.10f, 0.20f, 0.96f, 0.0f}, "e6");
        embeddingService.putInMemoryVector(p7.getId(), new float[]{0.0f, 0.0f, 0.0f, 1.0f}, "e7");
    }

    private Product add(String name, String brand, String category, String desc, String price, int stock, boolean available) {
        Product p = new Product();
        p.setName(name);
        p.setBrand(brand);
        p.setCategory(category);
        p.setDescription(desc);
        p.setPrice(new BigDecimal(price));
        p.setStockQuantity(stock);
        p.setAvailable(available);
        return productRepo.saveAndFlush(p);
    }

    @Test
    @DisplayName("Evaluation: Measures Precision@3, NDCG@3, Budget Violation Rate (0%), and Unsupported Claim Rate (0%)")
    void testSearchAndAiQualityMetrics() {
        Set<Integer> relevantLaptopsUnder60k = Set.of(catalog.get(0).getId(), catalog.get(1).getId());
        Set<Integer> allValidIds = new HashSet<>();
        catalog.forEach(p -> allValidIds.add(p.getId()));

        long startNs = System.nanoTime();
        HybridSearchRequest req = new HybridSearchRequest();
        req.setQuery("programming laptop");
        req.setCategory("Laptop");
        req.setMaxPrice(new BigDecimal("60000"));
        req.setLimit(3);
        List<HybridSearchResultDTO> hits = hybridSearchService.search(req, "eval_user");
        double searchLatencyMs = (System.nanoTime() - startNs) / 1_000_000.0;

        int k = 3;
        int tp = 0;
        double dcg = 0.0;
        int budgetViolations = 0;

        for (int i = 0; i < Math.min(k, hits.size()); i++) {
            ProductDetailDTO p = hits.get(i).getProduct();
            if (p.getPrice().compareTo(new BigDecimal("60000")) > 0) {
                budgetViolations++;
            }
            if (relevantLaptopsUnder60k.contains(p.getId())) {
                tp++;
                dcg += 1.0 / (Math.log(i + 2) / Math.log(2));
            }
        }
        double idcg = 1.0 + (1.0 / (Math.log(3) / Math.log(2))); // 2 relevant items
        double precisionAt2 = tp / (double) Math.max(1, hits.size());
        double ndcgAt3 = dcg / idcg;
        double budgetViolationRate = hits.isEmpty() ? 0.0 : (double) budgetViolations / hits.size();

        // AI chat grounding & unsupported product claim verification
        AiChatRequest aiReq = new AiChatRequest();
        aiReq.setMessage("programming laptop");
        aiReq.setCategory("Laptop");
        aiReq.setMaxBudget(60000);
        AiShoppingResponse aiRes = aiShoppingService.chat("eval_user", aiReq);

        long unsupportedClaims = aiRes.getRecommendedProducts().stream()
                .filter(p -> !allValidIds.contains(p.getId()) || p.getPrice().compareTo(new BigDecimal("60000")) > 0)
                .count();
        double unsupportedClaimRate = aiRes.getRecommendedProducts().isEmpty()
                ? 0.0
                : (double) unsupportedClaims / aiRes.getRecommendedProducts().size();

        System.out.printf(Locale.ROOT,
                "EVALUATION METRICS -> Precision: %.2f, NDCG@3: %.3f, BudgetViolationRate: %.2f, UnsupportedClaimRate: %.2f, SearchLatencyMs: %.2f%n",
                precisionAt2, ndcgAt3, budgetViolationRate, unsupportedClaimRate, searchLatencyMs);

        assertEquals(1.0, precisionAt2, 0.001, "All returned laptops under 60k must be relevant");
        assertEquals(1.0, ndcgAt3, 0.001, "Top ranked items must match ideal ranking");
        assertEquals(0.0, budgetViolationRate, "Budget violation rate must be 0%");
        assertEquals(0.0, unsupportedClaimRate, "Unsupported product claim rate must be 0%");
    }
}
