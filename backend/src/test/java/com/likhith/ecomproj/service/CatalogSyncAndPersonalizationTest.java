package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.HybridSearchRequest;
import com.likhith.ecomproj.dto.HybridSearchResultDTO;
import com.likhith.ecomproj.model.*;
import com.likhith.ecomproj.repo.CustomerPreferenceProfileRepo;
import com.likhith.ecomproj.repo.ProcessedEventRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class CatalogSyncAndPersonalizationTest {

    @Autowired
    private CatalogSyncConsumer catalogSyncConsumer;

    @Autowired
    private CustomerProfileService customerProfileService;

    @Autowired
    private TrendingService trendingService;

    @Autowired
    private HybridSearchService hybridSearchService;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private ProcessedEventRepo processedEventRepo;

    @Autowired
    private CustomerPreferenceProfileRepo profileRepo;

    private Product sonyHeadphones;
    private Product jblHeadphones;

    @BeforeEach
    void setUp() {
        embeddingService.clearInMemoryVectors();
        processedEventRepo.deleteAll();
        profileRepo.deleteAll();
        productRepo.deleteAll();

        sonyHeadphones = new Product();
        sonyHeadphones.setName("Sony WH-1000XM5");
        sonyHeadphones.setBrand("Sony");
        sonyHeadphones.setCategory("Headphone");
        sonyHeadphones.setDescription("Wireless ANC headphones");
        sonyHeadphones.setPrice(new BigDecimal("24999.00"));
        sonyHeadphones.setStockQuantity(10);
        sonyHeadphones.setAvailable(true);
        sonyHeadphones = productRepo.saveAndFlush(sonyHeadphones);

        jblHeadphones = new Product();
        jblHeadphones.setName("JBL Tune 770NC");
        jblHeadphones.setBrand("JBL");
        jblHeadphones.setCategory("Headphone");
        jblHeadphones.setDescription("Wireless ANC headphones");
        jblHeadphones.setPrice(new BigDecimal("6999.00"));
        jblHeadphones.setStockQuantity(15);
        jblHeadphones.setAvailable(true);
        jblHeadphones = productRepo.saveAndFlush(jblHeadphones);
    }

    @Test
    @DisplayName("CatalogSync: Handles duplicate, out-of-order, and delete events idempotently")
    void testCatalogSyncIdempotencyOutOfOrderAndDelete() {
        embeddingService.putInMemoryVector(sonyHeadphones.getId(), new float[]{1f, 0f, 0f}, "hash_sony");

        CatalogEvent newer = new CatalogEvent();
        newer.setEventId("cat_evt_newer");
        newer.setEventType("PRODUCT_PRICE_UPDATED");
        newer.setProductId(sonyHeadphones.getId());
        newer.setOccurredAt(2000L);
        catalogSyncConsumer.handleCatalogEvent(newer);
        assertTrue(processedEventRepo.existsByEventIdAndEventType("cat_evt_newer", "PRODUCT_PRICE_UPDATED"));

        // Duplicate event must be ignored cleanly
        catalogSyncConsumer.handleCatalogEvent(newer);

        // Older out-of-order event must be skipped without deleting embedding
        CatalogEvent staleDelete = new CatalogEvent();
        staleDelete.setEventId("cat_evt_stale_del");
        staleDelete.setEventType("PRODUCT_DELETED");
        staleDelete.setProductId(sonyHeadphones.getId());
        staleDelete.setOccurredAt(1000L);
        catalogSyncConsumer.handleCatalogEvent(staleDelete);

        assertFalse(embeddingService.searchByVector(new float[]{1f, 0f, 0f}, 1).isEmpty(),
                "Stale out-of-order delete must not wipe newer product embedding");

        // Fresh delete event removes embedding
        CatalogEvent freshDelete = new CatalogEvent();
        freshDelete.setEventId("cat_evt_fresh_del");
        freshDelete.setEventType("PRODUCT_DELETED");
        freshDelete.setProductId(sonyHeadphones.getId());
        freshDelete.setOccurredAt(3000L);
        catalogSyncConsumer.handleCatalogEvent(freshDelete);

        assertTrue(embeddingService.searchByVector(new float[]{1f, 0f, 0f}, 1).isEmpty());
    }

    @Test
    @DisplayName("Personalization: Learns preferences, boosts matching brand softly, and respects privacy opt-out")
    void testPersonalizationLifecycleAndPrivacyOptOut() {
        // Cold-start user
        Map<String, Object> cold = customerProfileService.getSafePreferencesForUser("new_shopper");
        assertEquals(true, cold.get("coldStart"));

        // Pseudonym hides username
        String pseudo = customerProfileService.pseudonymize("new_shopper");
        assertTrue(pseudo.startsWith("cust_"));
        assertFalse(pseudo.contains("new_shopper"));

        // Record purchase for Sony headphones (and verify PII stripping doesn't fail)
        customerProfileService.recordBehaviorEvent(
                "new_shopper",
                BehaviorEventType.ORDER_PAID,
                sonyHeadphones.getId(),
                new BigDecimal("24999.00"),
                Map.of("email", "secret@example.com", "source", "checkout")
        );

        Map<String, Object> learned = customerProfileService.getSafePreferencesForUser("new_shopper");
        assertEquals(false, learned.get("coldStart"));
        assertEquals(1, learned.get("orderCount"));

        // Soft boost prefers Sony when budget allows both, but hard budget ₹10,000 still filters out Sony!
        HybridSearchRequest unconstrained = new HybridSearchRequest();
        unconstrained.setQuery("Wireless ANC headphones");
        unconstrained.setLimit(5);
        List<HybridSearchResultDTO> ranked = hybridSearchService.search(unconstrained, "new_shopper");
        assertEquals(sonyHeadphones.getId(), ranked.get(0).getProduct().getId());

        HybridSearchRequest budgetCapped = new HybridSearchRequest();
        budgetCapped.setQuery("Wireless ANC headphones");
        budgetCapped.setMaxPrice(new BigDecimal("10000"));
        budgetCapped.setLimit(5);
        List<HybridSearchResultDTO> filtered = hybridSearchService.search(budgetCapped, "new_shopper");
        assertEquals(1, filtered.size());
        assertEquals(jblHeadphones.getId(), filtered.get(0).getProduct().getId(),
                "Hard budget constraint must override historical brand affinity");

        // Trending products populated
        assertFalse(trendingService.getTrendingProducts(5).isEmpty());

        // Privacy opt-out clears profile and disables personalization boost
        customerProfileService.setPersonalizationEnabled("new_shopper", false);
        Map<String, Object> optedOut = customerProfileService.getSafePreferencesForUser("new_shopper");
        assertEquals(false, optedOut.get("personalizationEnabled"));
        assertEquals(0.0, customerProfileService.computeSoftBoost("new_shopper", sonyHeadphones, null));
    }
}
