package com.likhith.ecomproj.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.Date;

@Entity
@Table(name = "customer_preference_profiles")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CustomerPreferenceProfile {

    @Id
    @Column(nullable = false)
    private String username;

    @Column(nullable = false)
    private String pseudonymousId;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String preferredCategoriesJson = "{}";

    @Column(columnDefinition = "TEXT", nullable = false)
    private String preferredBrandsJson = "{}";

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal avgSpend = BigDecimal.ZERO;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal minSpend = BigDecimal.ZERO;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal maxSpend = BigDecimal.ZERO;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String recentInterestsJson = "[]";

    @Column(columnDefinition = "TEXT", nullable = false)
    private String specPreferencesJson = "{}";

    @Column(nullable = false)
    private int orderCount = 0;

    @Column(nullable = false)
    private boolean personalizationEnabled = true;

    @Temporal(TemporalType.TIMESTAMP)
    @Column(nullable = false)
    private Date updatedAt = new Date();
}
