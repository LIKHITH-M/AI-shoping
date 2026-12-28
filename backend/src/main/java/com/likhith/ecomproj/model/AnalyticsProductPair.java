package com.likhith.ecomproj.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * Co-purchase recommendation rules populated offline by PySpark (FP-Growth / co-occurrence).
 */
@Entity
@Table(
        name = "analytics_product_pairs",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_analytics_pair",
                columnNames = {"product_id", "recommended_product_id"}
        ),
        indexes = @Index(
                name = "idx_analytics_pairs_product",
                columnList = "product_id, confidence, lift"
        )
)
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AnalyticsProductPair {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "product_id", nullable = false)
    private int productId;

    @Column(name = "recommended_product_id", nullable = false)
    private int recommendedProductId;

    @Column(nullable = false)
    private double confidence;

    @Column(nullable = false)
    private double support;

    @Column(nullable = false)
    private double lift;

    @Column(nullable = false, length = 32)
    private String source;

    @Column(name = "updated_at", nullable = false)
    private Date updatedAt;
}
