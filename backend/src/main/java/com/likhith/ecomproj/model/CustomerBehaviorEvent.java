package com.likhith.ecomproj.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.Map;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class CustomerBehaviorEvent implements Serializable {
    private String eventId;
    private String eventType;
    private int schemaVersion = 1;
    private String pseudonymousCustomerId;
    private Integer productId;
    private String category;
    private String brand;
    private long timestamp;
    private Map<String, Object> metadata;
}
