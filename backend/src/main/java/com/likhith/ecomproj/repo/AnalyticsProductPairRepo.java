package com.likhith.ecomproj.repo;

import com.likhith.ecomproj.model.AnalyticsProductPair;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AnalyticsProductPairRepo extends JpaRepository<AnalyticsProductPair, Long> {

    List<AnalyticsProductPair> findByProductIdOrderByConfidenceDescLiftDesc(int productId);
}
