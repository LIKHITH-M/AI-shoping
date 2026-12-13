package com.likhith.ecomproj.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class HybridSearchRequest {
    private String query = "";
    private String category;
    private String brand;
    private BigDecimal minPrice;
    private BigDecimal maxPrice;
    private Map<String, String> requiredAttributes = new LinkedHashMap<>();
    private boolean onlyAvailable = true;
    private int limit = 10;
}
