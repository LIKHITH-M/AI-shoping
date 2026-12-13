package com.likhith.ecomproj.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.model.*;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import com.likhith.ecomproj.repo.CustomerPreferenceProfileRepo;
import com.likhith.ecomproj.repo.ProductRepo;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Collects sanitized customer behavior events, emits pseudonymous Kafka events to `user-behavior-events`,
 * maintains exponential time-decay preference profiles in PostgreSQL + Redis, and provides soft
 * ranking signals for HybridSearch and AI recommendations with cold-start & privacy opt-out support.
 */
@Service
@Slf4j
public class CustomerProfileService
        implements HybridSearchService.PersonalizationScoringHook, AiShoppingTools.UserPreferenceFacade {

    private static final double DECAY_LAMBDA_PER_HOUR = 0.015; // Half-life ~46 hours for browsing interest
    private static final long DEDUP_WINDOW_MS = 10_000L;

    @Autowired
    private CustomerPreferenceProfileRepo profileRepo;

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired(required = false)
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired(required = false)
    @Qualifier("genericKafkaTemplate")
    private KafkaTemplate<String, Object> genericKafkaTemplate;

    @Autowired(required = false)
    private TrendingService trendingService;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Value("${app.privacy.pseudonym-salt:ecom_pseudonym_salt_v1}")
    private String pseudonymSalt = "ecom_pseudonym_salt_v1";

    @Value("${spring.kafka.listener.auto-startup:false}")
    private boolean kafkaEnabled = false;

    private final Map<String, Long> recentDedup = new ConcurrentHashMap<>();

    public String pseudonymize(String username) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((pseudonymSalt + ":" + username).getBytes(StandardCharsets.UTF_8));
            return "cust_" + HexFormat.of().formatHex(hash).substring(0, 24);
        } catch (Exception e) {
            return "cust_" + Integer.toHexString(username.hashCode());
        }
    }

    /**
     * Records a customer behavior interaction, deduplicating bursts, stripping PII,
     * publishing to Kafka `user-behavior-events`, and updating baseline profile asynchronously/incrementally.
     */
    @Transactional
    public void recordBehaviorEvent(
            String username,
            BehaviorEventType eventType,
            Integer productId,
            BigDecimal orderAmount,
            Map<String, Object> metadata) {

        if (username == null || username.isBlank() || eventType == null) {
            return;
        }

        CustomerPreferenceProfile profile = getOrCreateProfile(username);
        if (!profile.isPersonalizationEnabled()) {
            log.debug("Personalization opted out for user {}; skipping behavior profile update", username);
            return;
        }

        String dedupKey = username + "|" + eventType.name() + "|" + (productId != null ? productId : 0);
        long now = System.currentTimeMillis();
        Long prev = recentDedup.get(dedupKey);
        if (prev != null && (now - prev) < DEDUP_WINDOW_MS
                && eventType != BehaviorEventType.ORDER_PLACED
                && eventType != BehaviorEventType.ORDER_PAID) {
            return;
        }
        recentDedup.put(dedupKey, now);

        Product product = productId != null ? productRepo.findById(productId).orElse(null) : null;
        String category = product != null ? product.getCategory() : (metadata != null ? asString(metadata.get("category")) : null);
        String brand = product != null ? product.getBrand() : (metadata != null ? asString(metadata.get("brand")) : null);

        // Publish sanitized pseudonymous event to Kafka
        CustomerBehaviorEvent kafkaEvent = new CustomerBehaviorEvent(
                UUID.randomUUID().toString(),
                eventType.name(),
                1,
                profile.getPseudonymousId(),
                productId,
                category,
                brand,
                now,
                sanitizeMetadata(metadata)
        );

        if (kafkaEnabled && genericKafkaTemplate != null) {
            try {
                genericKafkaTemplate.send("user-behavior-events", profile.getPseudonymousId(), kafkaEvent);
            } catch (Exception e) {
                log.debug("Kafka unavailable for behavior event {}: {}", eventType, e.getMessage());
            }
        }

        if (trendingService != null && productId != null) {
            trendingService.recordInteraction(productId, eventWeight(eventType));
        }

        // Update baseline profile in PostgreSQL + Redis
        applyInteractionToProfile(profile, eventType, product, category, brand, orderAmount, now);
        profileRepo.save(profile);
        evictProfileCache(username);

        if (meterRegistry != null) {
            meterRegistry.counter("behavior.events.processed", "type", eventType.name()).increment();
        }
    }

    @Transactional
    public CustomerPreferenceProfile setPersonalizationEnabled(String username, boolean enabled) {
        CustomerPreferenceProfile profile = getOrCreateProfile(username);
        profile.setPersonalizationEnabled(enabled);
        if (!enabled) {
            profile.setPreferredCategoriesJson("{}");
            profile.setPreferredBrandsJson("{}");
            profile.setRecentInterestsJson("[]");
            profile.setSpecPreferencesJson("{}");
        }
        profile.setUpdatedAt(new Date());
        CustomerPreferenceProfile saved = profileRepo.save(profile);
        evictProfileCache(username);
        return saved;
    }

    public CustomerPreferenceProfile getProfileCached(String username) {
        String key = "customer_profile::" + username;
        if (redisTemplate != null) {
            try {
                Object cached = redisTemplate.opsForValue().get(key);
                if (cached instanceof CustomerPreferenceProfile p) {
                    return p;
                }
            } catch (Exception ignored) {
            }
        }
        CustomerPreferenceProfile profile = getOrCreateProfile(username);
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(key, profile, Duration.ofMinutes(15));
            } catch (Exception ignored) {
            }
        }
        return profile;
    }

    @Override
    public Map<String, Object> getSafePreferencesForUser(String username) {
        CustomerPreferenceProfile profile = getProfileCached(username);
        if (!profile.isPersonalizationEnabled()) {
            return Map.of("personalizationEnabled", false, "coldStart", true);
        }
        Map<String, Double> categories = parseDoubleMap(profile.getPreferredCategoriesJson());
        Map<String, Double> brands = parseDoubleMap(profile.getPreferredBrandsJson());
        List<Map<String, Object>> recent = parseList(profile.getRecentInterestsJson());

        Map<String, Object> safe = new LinkedHashMap<>();
        safe.put("personalizationEnabled", true);
        safe.put("coldStart", categories.isEmpty() && profile.getOrderCount() == 0);
        safe.put("preferredCategories", categories);
        safe.put("preferredBrands", brands);
        safe.put("avgSpend", profile.getAvgSpend());
        safe.put("minSpend", profile.getMinSpend());
        safe.put("maxSpend", profile.getMaxSpend());
        safe.put("recentInterests", recent);
        safe.put("orderCount", profile.getOrderCount());
        return safe;
    }

    /**
     * Soft ranking boost in [0.0, 0.015] so customer preferences gently break ties without ever
     * overriding mandatory budgets, specs, or strong keyword/semantic matches.
     */
    @Override
    public double computeSoftBoost(String username, Product product, ProductCatalogDocument doc) {
        if (username == null || username.isBlank() || product == null) {
            return 0.0;
        }
        CustomerPreferenceProfile profile = getProfileCached(username);
        if (!profile.isPersonalizationEnabled()) {
            return 0.0;
        }

        Map<String, Double> categories = parseDoubleMap(profile.getPreferredCategoriesJson());
        Map<String, Double> brands = parseDoubleMap(profile.getPreferredBrandsJson());
        if (categories.isEmpty() && brands.isEmpty()) {
            return 0.0;
        }

        double catWeight = product.getCategory() != null
                ? categories.getOrDefault(product.getCategory().toLowerCase(Locale.ROOT), 0.0)
                : 0.0;
        double brandWeight = product.getBrand() != null
                ? brands.getOrDefault(product.getBrand().toLowerCase(Locale.ROOT), 0.0)
                : 0.0;

        double maxCat = categories.values().stream().mapToDouble(Double::doubleValue).max().orElse(1.0);
        double maxBrand = brands.values().stream().mapToDouble(Double::doubleValue).max().orElse(1.0);

        double normCat = maxCat > 0 ? Math.min(1.0, catWeight / maxCat) : 0.0;
        double normBrand = maxBrand > 0 ? Math.min(1.0, brandWeight / maxBrand) : 0.0;
        return (0.010 * normCat) + (0.005 * normBrand);
    }

    private CustomerPreferenceProfile getOrCreateProfile(String username) {
        return profileRepo.findById(username).orElseGet(() -> {
            CustomerPreferenceProfile p = new CustomerPreferenceProfile();
            p.setUsername(username);
            p.setPseudonymousId(pseudonymize(username));
            p.setPersonalizationEnabled(true);
            p.setUpdatedAt(new Date());
            return profileRepo.save(p);
        });
    }

    private void applyInteractionToProfile(
            CustomerPreferenceProfile profile,
            BehaviorEventType eventType,
            Product product,
            String category,
            String brand,
            BigDecimal orderAmount,
            long nowMs) {

        double ageHours = profile.getUpdatedAt() != null
                ? Math.max(0.0, (nowMs - profile.getUpdatedAt().getTime()) / 3_600_000.0)
                : 0.0;
        double decayFactor = Math.exp(-DECAY_LAMBDA_PER_HOUR * ageHours);
        double weight = eventWeight(eventType);

        Map<String, Double> catScores = parseDoubleMap(profile.getPreferredCategoriesJson());
        catScores.replaceAll((k, v) -> v * decayFactor);
        if (category != null && !category.isBlank()) {
            String key = category.trim().toLowerCase(Locale.ROOT);
            catScores.put(key, catScores.getOrDefault(key, 0.0) + weight);
        }

        Map<String, Double> brandScores = parseDoubleMap(profile.getPreferredBrandsJson());
        brandScores.replaceAll((k, v) -> v * decayFactor);
        if (brand != null && !brand.isBlank()) {
            String key = brand.trim().toLowerCase(Locale.ROOT);
            brandScores.put(key, brandScores.getOrDefault(key, 0.0) + weight);
        }

        List<Map<String, Object>> recent = new ArrayList<>(parseList(profile.getRecentInterestsJson()));
        if (product != null) {
            recent.removeIf(item -> Objects.equals(item.get("productId"), product.getId()));
            recent.add(0, Map.of(
                    "productId", product.getId(),
                    "name", product.getName(),
                    "category", product.getCategory() != null ? product.getCategory() : "",
                    "eventType", eventType.name(),
                    "timestamp", nowMs
            ));
            if (recent.size() > 15) {
                recent = recent.subList(0, 15);
            }
        }

        if ((eventType == BehaviorEventType.ORDER_PLACED || eventType == BehaviorEventType.ORDER_PAID)
                && orderAmount != null && orderAmount.compareTo(BigDecimal.ZERO) > 0) {
            int prevCount = profile.getOrderCount();
            int nextCount = prevCount + 1;
            BigDecimal prevAvg = profile.getAvgSpend() != null ? profile.getAvgSpend() : BigDecimal.ZERO;
            BigDecimal newAvg = prevAvg.multiply(BigDecimal.valueOf(prevCount))
                    .add(orderAmount)
                    .divide(BigDecimal.valueOf(nextCount), 2, RoundingMode.HALF_UP);
            profile.setAvgSpend(newAvg);
            profile.setMinSpend(prevCount == 0 ? orderAmount : profile.getMinSpend().min(orderAmount));
            profile.setMaxSpend(prevCount == 0 ? orderAmount : profile.getMaxSpend().max(orderAmount));
            profile.setOrderCount(nextCount);
        }

        try {
            profile.setPreferredCategoriesJson(objectMapper.writeValueAsString(catScores));
            profile.setPreferredBrandsJson(objectMapper.writeValueAsString(brandScores));
            profile.setRecentInterestsJson(objectMapper.writeValueAsString(recent));
        } catch (Exception e) {
            log.warn("Failed serializing preference profile for {}: {}", profile.getUsername(), e.getMessage());
        }
        profile.setUpdatedAt(new Date(nowMs));
    }

    private double eventWeight(BehaviorEventType type) {
        return switch (type) {
            case ORDER_PAID, ORDER_PLACED -> 5.0;
            case AI_RECOMMENDATION_ACCEPTED, CART_ITEM_ADDED -> 3.0;
            case AI_RECOMMENDATION_CLICKED -> 2.0;
            case PRODUCT_VIEWED -> 1.0;
            case PRODUCT_SEARCHED -> 0.8;
            case AI_RECOMMENDATION_SHOWN -> 0.2;
            case CART_ITEM_REMOVED -> -0.5;
        };
    }

    private Map<String, Object> sanitizeMetadata(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String k = e.getKey() != null ? e.getKey().toLowerCase(Locale.ROOT) : "";
            if (k.contains("email") || k.contains("password") || k.contains("token")
                    || k.contains("payment") || k.contains("phone") || k.contains("secret")) {
                continue;
            }
            clean.put(e.getKey(), e.getValue());
        }
        return clean;
    }

    private void evictProfileCache(String username) {
        if (redisTemplate != null) {
            try {
                redisTemplate.delete("customer_profile::" + username);
            } catch (Exception ignored) {
            }
        }
    }

    private Map<String, Double> parseDoubleMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private List<Map<String, Object>> parseList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private String asString(Object o) {
        return o == null ? null : o.toString();
    }
}
