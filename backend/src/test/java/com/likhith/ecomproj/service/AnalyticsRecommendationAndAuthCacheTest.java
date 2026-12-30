package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.FrequentlyBoughtTogetherDTO;
import com.likhith.ecomproj.model.AnalyticsProductPair;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.User;
import com.likhith.ecomproj.repo.AnalyticsProductPairRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import com.likhith.ecomproj.repo.UserRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class AnalyticsRecommendationAndAuthCacheTest {

    @Autowired
    private AnalyticsRecommendationService recommendationService;

    @Autowired
    private AnalyticsProductPairRepo pairRepo;

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CacheManager cacheManager;

    private Product anchor;
    private Product sameCategoryPeer;
    private Product companion;

    private void clearFbtCache() {
        if (cacheManager != null) {
            try {
                Cache fbtCache = cacheManager.getCache("product_fbt");
                if (fbtCache != null) {
                    fbtCache.clear();
                }
            } catch (RuntimeException ignored) {
                // Redis is absent in CI/unit test environments; AOP fallback handles it gracefully
            }
        }
    }

    @BeforeEach
    void setup() {
        pairRepo.deleteAll();
        clearFbtCache();

        List<Product> staleFbt = productRepo.findAll().stream()
                .filter(p -> "FBT-Electronics".equals(p.getCategory()) || "FBT-Accessories".equals(p.getCategory()))
                .toList();
        if (!staleFbt.isEmpty()) {
            productRepo.deleteAllInBatch(staleFbt);
        }

        // Always create isolated products so category fallback does not depend on shared H2 state/order
        anchor = productRepo.save(makeProduct("FBT Test Anchor", "FBT-Electronics"));
        sameCategoryPeer = productRepo.save(makeProduct("FBT Test Monitor", "FBT-Electronics"));
        companion = productRepo.save(makeProduct("FBT Test Mouse", "FBT-Accessories"));
    }

    private Product makeProduct(String name, String category) {
        Product p = new Product();
        p.setName(name);
        p.setBrand("Brand");
        p.setCategory(category);
        p.setPrice(new BigDecimal("1999.00"));
        p.setStockQuantity(10);
        p.setAvailable(true);
        p.setReleaseDate(new Date());
        return p;
    }

    @Test
    void returnsSparkAnalyticsPairsWhenPresentAndCategoryFallbackWhenAbsent() {
        // 1. Cold-start fallback when analytics_product_pairs has no entries for anchor
        FrequentlyBoughtTogetherDTO fallback = recommendationService.getFrequentlyBoughtTogether(anchor.getId(), 4);
        assertEquals("category-fallback", fallback.getSource());
        assertEquals(1, fallback.getItems().size());
        assertEquals(sameCategoryPeer.getId(), fallback.getItems().get(0).getId());
        assertTrue(fallback.getItems().stream().noneMatch(i -> i.getId() == anchor.getId()));
        assertTrue(fallback.getItems().stream().allMatch(i -> i.getCategory().equalsIgnoreCase(anchor.getCategory())));

        // 2. Populated Spark FP-Growth rule overrides fallback (clear cache so updated pairs are read)
        AnalyticsProductPair pair = new AnalyticsProductPair();
        pair.setProductId(anchor.getId());
        pair.setRecommendedProductId(companion.getId());
        pair.setConfidence(0.68);
        pair.setSupport(0.12);
        pair.setLift(2.4);
        pair.setSource("fpgrowth");
        pair.setUpdatedAt(new Date());
        pairRepo.save(pair);
        clearFbtCache();

        FrequentlyBoughtTogetherDTO analytics = recommendationService.getFrequentlyBoughtTogether(anchor.getId(), 4);
        assertEquals("fpgrowth", analytics.getSource());
        assertEquals(1, analytics.getItems().size());
        assertEquals(companion.getId(), analytics.getItems().get(0).getId());
    }

    @Test
    void cachesUserAuthAndEvictsOnDelete() {
        UserRepo mockRepo = mock(UserRepo.class);
        CacheManager cm = new ConcurrentMapCacheManager("user_auth");

        User user = new User();
        user.setId(42);
        user.setUsername("cache_tester");
        user.setPassword("hashed_pw");
        user.setRole("USER");
        when(mockRepo.findByUsername("cache_tester")).thenReturn(user);
        when(mockRepo.findById(42)).thenReturn(java.util.Optional.of(user));

        MyUserDetailsService detailsService = new MyUserDetailsService();
        ReflectionTestUtils.setField(detailsService, "userRepo", mockRepo);
        ReflectionTestUtils.setField(detailsService, "cacheManager", cm);

        UserDetails d1 = detailsService.loadUserByUsername("cache_tester");
        UserDetails d2 = detailsService.loadUserByUsername("cache_tester");
        assertEquals("cache_tester", d1.getUsername());
        assertEquals(d1.getAuthorities(), d2.getAuthorities());
        verify(mockRepo, times(1)).findByUsername("cache_tester");

        UserService userService = new UserService();
        ReflectionTestUtils.setField(userService, "userRepo", mockRepo);
        ReflectionTestUtils.setField(userService, "cacheManager", cm);
        userService.deleteUser(42);

        Cache cache = cm.getCache("user_auth");
        assertNotNull(cache);
        assertNull(cache.get("cache_tester"));
    }
}
