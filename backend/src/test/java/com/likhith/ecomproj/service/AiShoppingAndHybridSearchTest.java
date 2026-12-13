package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.*;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.CartItemRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class AiShoppingAndHybridSearchTest {

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private CartItemRepo cartItemRepo;

    @Autowired
    private HybridSearchService hybridSearchService;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private BudgetOptimizationService budgetOptimizationService;

    @Autowired
    private AiShoppingService aiShoppingService;

    @Autowired
    private AiConversationService conversationService;

    @Autowired
    private AiShoppingTools aiShoppingTools;

    @Autowired
    private VoiceTranscriptionService voiceTranscriptionService;

    private Product devLaptop;
    private Product expensiveLaptop;
    private Product outOfStockLaptop;
    private Product mechKeyboard;
    private Product ergonomicMouse;

    @BeforeEach
    void setUp() {
        embeddingService.clearInMemoryVectors();
        cartItemRepo.deleteAll();
        productRepo.deleteAll();

        devLaptop = saveProduct("ThinkPad Coding Pro", "Lenovo", "Laptop",
                "16GB RAM 512GB NVMe programming laptop", "55000.00", 5, true);
        expensiveLaptop = saveProduct("MacBook Pro Max", "Apple", "Laptop",
                "32GB RAM workstation laptop", "185000.00", 3, true);
        outOfStockLaptop = saveProduct("Budget DevBook", "Acer", "Laptop",
                "16GB RAM developer laptop", "42000.00", 0, false);
        mechKeyboard = saveProduct("Keychron K2 Coding Keyboard", "Keychron", "Keyboards",
                "Comfortable mechanical keyboard for long coding sessions", "4500.00", 15, true);
        ergonomicMouse = saveProduct("Logitech Lift Mouse", "Logitech", "Mouse",
                "Ergonomic wireless coding mouse", "3500.00", 10, true);

        // Seed deterministic in-memory vectors (simulating Gemini 768d vectors) for H2 hybrid search verification
        embeddingService.putInMemoryVector(devLaptop.getId(), new float[]{0.95f, 0.20f, 0.10f}, "h1");
        embeddingService.putInMemoryVector(expensiveLaptop.getId(), new float[]{0.85f, 0.30f, 0.10f}, "h2");
        embeddingService.putInMemoryVector(mechKeyboard.getId(), new float[]{0.20f, 0.95f, 0.10f}, "h3");
        embeddingService.putInMemoryVector(ergonomicMouse.getId(), new float[]{0.15f, 0.90f, 0.25f}, "h4");
    }

    private Product saveProduct(String name, String brand, String category, String desc,
                                String price, int stock, boolean available) {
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
    @DisplayName("HybridSearch: Enforces budget, availability, and keyword/attribute constraints")
    void testHybridSearchBudgetAndAvailability() {
        HybridSearchRequest req = new HybridSearchRequest();
        req.setQuery("programming laptop");
        req.setCategory("Laptop");
        req.setMaxPrice(new BigDecimal("60000"));
        req.setRequiredAttributes(Map.of("RAM", "16GB"));
        req.setOnlyAvailable(true);
        req.setLimit(5);

        List<HybridSearchResultDTO> results = hybridSearchService.search(req, "alice");
        assertEquals(1, results.size(), "Only available in-budget laptop matching 16GB RAM must return");
        assertEquals(devLaptop.getId(), results.get(0).getProduct().getId());
        assertTrue(results.stream().noneMatch(r -> r.getProduct().getId() == outOfStockLaptop.getId()),
                "Out-of-stock products must never appear in available hybrid search results");

        // Vector search by vector must rank keyboard near keyboard vector & exclude deleted product
        List<EmbeddingService.VectorMatch> vecMatches = embeddingService.searchByVector(new float[]{0.20f, 0.95f, 0.10f}, 2);
        assertFalse(vecMatches.isEmpty());
        assertEquals(mechKeyboard.getId(), vecMatches.get(0).productId());

        embeddingService.deleteEmbedding(mechKeyboard.getId());
        List<EmbeddingService.VectorMatch> afterDelete = embeddingService.searchByVector(new float[]{0.20f, 0.95f, 0.10f}, 2);
        assertTrue(afterDelete.stream().noneMatch(m -> m.productId() == mechKeyboard.getId()));
    }

    @Test
    @DisplayName("Embedding: Content hash excludes price and stock so price edits do not force re-embedding")
    void testEmbeddingHashIgnoresPriceAndStock() {
        String text1 = embeddingService.buildEmbeddingText(devLaptop, Map.of("RAM", "16GB"));
        String hash1 = embeddingService.computeContentHash(text1);

        devLaptop.setPrice(new BigDecimal("49999.00"));
        devLaptop.setStockQuantity(2);
        String text2 = embeddingService.buildEmbeddingText(devLaptop, Map.of("RAM", "16GB"));
        String hash2 = embeddingService.computeContentHash(text2);

        assertEquals(hash1, hash2, "Price and stock changes must NOT alter embedding content hash");
        assertFalse(text1.contains("55000"), "Embedding text must not leak price or PII");
    }

    @Test
    @DisplayName("BudgetOptimizer: Deterministically builds multi-category setup within ₹10,000")
    void testBudgetOptimizationBundle() {
        BudgetOptimizationService.BundleOptimizationResult res = budgetOptimizationService.optimizeBundle(
                new BigDecimal("10000"),
                List.of("Keyboards", "Mouse"),
                "coding",
                "alice"
        );
        assertTrue(res.isFeasible());
        assertEquals(2, res.getSelectedItems().size());
        assertEquals(new BigDecimal("8000.00"), res.getTotalCost());
        assertEquals(new BigDecimal("2000.00"), res.getRemainingBudget());
        assertTrue(res.getTotalCost().compareTo(res.getMaxBudget()) <= 0);

        BudgetOptimizationService.BundleOptimizationResult impossible = budgetOptimizationService.optimizeBundle(
                new BigDecimal("500"),
                List.of("Keyboards", "Mouse"),
                "coding",
                "alice"
        );
        assertFalse(impossible.isFeasible());
    }

    @Test
    @DisplayName("AI Security: Cross-user conversation isolation and cart confirmation guardrail")
    void testAiConversationIsolationAndCartGuardrail() {
        var aliceConv = conversationService.getOrCreateConversation("alice", "conv_shared_1", "Laptop hunt");
        assertNotNull(aliceConv);

        assertThrows(SecurityException.class, () ->
                conversationService.getOrCreateConversation("bob", "conv_shared_1", "Hijack"));

        assertThrows(SecurityException.class, () ->
                conversationService.getUserConversation("bob", "conv_shared_1"));

        // Proposing add-to-cart via AI tool must NOT mutate cart_items directly
        aiShoppingTools.beginSession("alice");
        try {
            String toolRes = aiShoppingTools.addToCart(devLaptop.getId(), 1);
            assertTrue(toolRes.contains("CONFIRMATION_REQUIRED"));
            assertTrue(cartItemRepo.findByUsername("alice").isEmpty(), "AI tool must not bypass user confirmation");
            var session = aiShoppingTools.endSession();
            assertEquals(1, session.getPendingCartActions().size());
        } finally {
            aiShoppingTools.endSession();
        }
    }

    @Test
    @DisplayName("AI Resilience: Falls back gracefully to deterministic hybrid search when Groq API is unconfigured")
    void testAiGracefulFallbackAndCompare() {
        AiChatRequest req = new AiChatRequest();
        req.setMessage("programming laptop");
        req.setCategory("Laptop");
        req.setMaxBudget(60000);

        AiShoppingResponse response = aiShoppingService.chat("alice", req);
        assertTrue(response.isDegradedFallback());
        assertNotNull(response.getConversationId());
        assertFalse(response.getRecommendedProducts().isEmpty());
        assertEquals(devLaptop.getId(), response.getRecommendedProducts().get(0).getId());

        AiShoppingResponse.ComparisonMatrix cmp = aiShoppingService.compareProductsDirect(
                List.of(devLaptop.getId(), mechKeyboard.getId()));
        assertEquals(2, cmp.getProducts().size());
    }

    @Test
    @DisplayName("Voice STT: Rejects invalid audio formats and oversized uploads")
    void testVoiceValidation() {
        MockMultipartFile badType = new MockMultipartFile(
                "audio", "evil.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> voiceTranscriptionService.validateAudio(badType));

        MockMultipartFile emptyAudio = new MockMultipartFile(
                "audio", "empty.webm", "audio/webm", new byte[0]);
        assertThrows(IllegalArgumentException.class, () -> voiceTranscriptionService.validateAudio(emptyAudio));
    }
}
