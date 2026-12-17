package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.repo.ProductRepo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Sliding-window trending products aggregator (24-hour rolling window) backed by Redis caching
 * with in-memory fallback, serving cold-start customers and homepage discovery.
 */
@Service
public class TrendingService {

    private static final long WINDOW_MS = 24 * 60 * 60_000L;

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CatalogDocumentService catalogDocumentService;

    @Autowired(required = false)
    private RedisTemplate<String, Object> redisTemplate;

    private record WeightedHit(long timestamp, double weight) {}
    private final Map<Integer, List<WeightedHit>> windowHits = new ConcurrentHashMap<>();

    public void recordInteraction(int productId, double weight) {
        long now = System.currentTimeMillis();
        List<WeightedHit> list = windowHits.computeIfAbsent(productId, k -> Collections.synchronizedList(new ArrayList<>()));
        list.add(new WeightedHit(now, weight));
        if (redisTemplate != null) {
            try {
                redisTemplate.delete("trending::products");
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    public List<ProductDetailDTO> getTrendingProducts(int limit) {
        int max = Math.min(Math.max(limit, 1), 20);
        if (redisTemplate != null) {
            try {
                Object cached = redisTemplate.opsForValue().get("trending::products");
                if (cached instanceof List<?> list && !list.isEmpty()) {
                    return ((List<ProductDetailDTO>) list).stream().limit(max).toList();
                }
            } catch (Exception ignored) {
            }
        }

        long cutoff = System.currentTimeMillis() - WINDOW_MS;
        Map<Integer, Double> scores = new HashMap<>();
        for (Map.Entry<Integer, List<WeightedHit>> entry : windowHits.entrySet()) {
            List<WeightedHit> hits = entry.getValue();
            synchronized (hits) {
                hits.removeIf(h -> h.timestamp() < cutoff);
                double sum = hits.stream().mapToDouble(WeightedHit::weight).sum();
                if (sum > 0) {
                    scores.put(entry.getKey(), sum);
                }
            }
        }

        List<Product> available = productRepo.findAll().stream()
                .filter(p -> p.isAvailable() && p.getStockQuantity() > 0)
                .sorted((a, b) -> Double.compare(
                        scores.getOrDefault(b.getId(), 0.0),
                        scores.getOrDefault(a.getId(), 0.0)))
                .limit(max)
                .toList();

        List<ProductDetailDTO> result = available.stream()
                .map(p -> ProductDetailDTO.from(p,
                        catalogDocumentService != null && catalogDocumentService.isEnabled()
                                ? catalogDocumentService.findByProductId(p.getId()).orElse(null)
                                : null))
                .collect(Collectors.toCollection(ArrayList::new));

        if (redisTemplate != null && !result.isEmpty()) {
            try {
                redisTemplate.opsForValue().set("trending::products", result, Duration.ofMinutes(5));
            } catch (Exception ignored) {
            }
        }
        return result;
    }
}
