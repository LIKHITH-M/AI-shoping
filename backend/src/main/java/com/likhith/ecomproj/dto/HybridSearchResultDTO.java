package com.likhith.ecomproj.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class HybridSearchResultDTO {
    private ProductDetailDTO product;
    private double hybridScore;
    private double keywordScore;
    private double semanticScore;
    private double preferenceBoost;
    private String matchReason;
}
