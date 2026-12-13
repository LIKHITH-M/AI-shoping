package com.likhith.ecomproj.model.mongo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.*;

/**
 * Authoritative MongoDB document for descriptive product catalog information,
 * flexible category-specific specifications, and SeaweedFS media references.
 * Linked to PostgreSQL Product via canonical integer productId.
 */
@Document(collection = "product_catalog")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProductCatalogDocument {

    @Id
    private String id;

    @Indexed(unique = true)
    private Integer productId;

    private String name;

    @Indexed
    private String brand;

    @Indexed
    private String category;

    private String description;

    private Map<String, Object> attributes = new LinkedHashMap<>();

    private Map<String, Object> metadata = new LinkedHashMap<>();

    private List<MediaAsset> media = new ArrayList<>();

    private int schemaVersion = 1;

    private Long catalogVersion = 1L;

    private Date updatedAt = new Date();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MediaAsset {
        private String objectKey;
        private String bucket;
        private String fileName;
        private String contentType;
        private long sizeBytes;
        private String checksumSha256;
        private boolean primary;
        private Date uploadedAt = new Date();
    }
}
