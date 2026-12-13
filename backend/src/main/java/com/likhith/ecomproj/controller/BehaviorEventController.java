package com.likhith.ecomproj.controller;

import com.likhith.ecomproj.dto.ProductDetailDTO;
import com.likhith.ecomproj.model.BehaviorEventType;
import com.likhith.ecomproj.model.CustomerPreferenceProfile;
import com.likhith.ecomproj.service.CustomerProfileService;
import com.likhith.ecomproj.service.TrendingService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class BehaviorEventController {

    @Autowired
    private CustomerProfileService customerProfileService;

    @Autowired
    private TrendingService trendingService;

    public record BehaviorEventRequest(
            String eventType,
            Integer productId,
            Map<String, Object> metadata
    ) {}

    public record PrivacyToggleRequest(boolean personalizationEnabled) {}

    @PostMapping("/events/behavior")
    public ResponseEntity<Map<String, String>> trackBehavior(@RequestBody BehaviorEventRequest request) {
        if (request == null || request.eventType() == null || request.eventType().isBlank()) {
            throw new IllegalArgumentException("eventType is required");
        }
        BehaviorEventType type;
        try {
            type = BehaviorEventType.valueOf(request.eventType().trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported behavior eventType: " + request.eventType());
        }

        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        customerProfileService.recordBehaviorEvent(username, type, request.productId(), null, request.metadata());
        return ResponseEntity.accepted().body(Map.of("status", "accepted"));
    }

    @GetMapping("/preferences/me")
    public ResponseEntity<Map<String, Object>> getMyPreferences() {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        return ResponseEntity.ok(customerProfileService.getSafePreferencesForUser(username));
    }

    @GetMapping("/privacy/personalization")
    public ResponseEntity<Map<String, Object>> getPersonalizationStatus() {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        CustomerPreferenceProfile profile = customerProfileService.getProfileCached(username);
        return ResponseEntity.ok(Map.of("personalizationEnabled", profile.isPersonalizationEnabled()));
    }

    @PutMapping("/privacy/personalization")
    public ResponseEntity<Map<String, Object>> updatePersonalization(@RequestBody PrivacyToggleRequest request) {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        CustomerPreferenceProfile updated = customerProfileService.setPersonalizationEnabled(
                username, request.personalizationEnabled());
        return ResponseEntity.ok(Map.of("personalizationEnabled", updated.isPersonalizationEnabled()));
    }

    @GetMapping("/products/trending")
    public ResponseEntity<List<ProductDetailDTO>> getTrendingProducts(
            @RequestParam(defaultValue = "8") int limit) {
        return ResponseEntity.ok(trendingService.getTrendingProducts(limit));
    }
}
