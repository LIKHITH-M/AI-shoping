package com.likhith.ecomproj.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Map;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class CatalogEvent implements Serializable {
    private String eventId;
    private String eventType; // PRODUCT_CREATED, PRODUCT_UPDATED, PRODUCT_DELETED, PRODUCT_PRICE_UPDATED, INVENTORY_UPDATED
    private int schemaVersion = 1;
    private int productId;
    private String name;
    private String description;
    private String brand;
    private String category;
    private BigDecimal price;
    private boolean available;
    private int stockQuantity;
    private Map<String, Object> attributes;
    private long occurredAt;
}
