package com.likhith.ecomproj.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class FrequentlyBoughtTogetherDTO {
    private int productId;
    private String source;
    private List<ProductSummaryDTO> items = new ArrayList<>();
}
