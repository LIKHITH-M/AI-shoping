package com.likhith.ecomproj.dto;

import com.likhith.ecomproj.model.Product;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Backward-compatible product creation/update payload accepting relational pricing/stock fields
 * alongside flexible category-specific MongoDB attributes and metadata.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProductPayloadDTO {

    private Integer id;
    private String name;
    private String description;
    private String brand;
    private BigDecimal price;
    private String category;
    private Date releaseDate;
    private boolean available;
    private int stockQuantity;

    private Map<String, Object> attributes = new LinkedHashMap<>();
    private Map<String, Object> metadata = new LinkedHashMap<>();

    public Product toProductEntity() {
        Product product = new Product();
        if (id != null) {
            product.setId(id);
        }
        product.setName(name);
        product.setDescription(description);
        product.setBrand(brand);
        product.setPrice(price);
        product.setCategory(category);
        product.setReleaseDate(releaseDate);
        product.setAvailable(available);
        product.setStockQuantity(stockQuantity);
        return product;
    }
}
