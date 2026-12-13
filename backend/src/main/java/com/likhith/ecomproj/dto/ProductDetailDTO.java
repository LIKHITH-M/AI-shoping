package com.likhith.ecomproj.dto;

import com.likhith.ecomproj.model.Product;
import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.*;

/**
 * Polyglot product detail view merging authoritative pricing/inventory from PostgreSQL
 * with authoritative descriptive details, flexible specs, and SeaweedFS media refs from MongoDB.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProductDetailDTO {

    private int id;
    private String name;
    private String description;
    private String brand;
    private BigDecimal price;
    private String category;
    private Date releaseDate;
    private boolean available;
    private int stockQuantity;
    private String imageName;
    private String imageType;

    private Map<String, Object> attributes = new LinkedHashMap<>();
    private Map<String, Object> metadata = new LinkedHashMap<>();
    private List<ProductCatalogDocument.MediaAsset> media = new ArrayList<>();
    private String imageUrl;

    public static ProductDetailDTO from(Product product, ProductCatalogDocument doc) {
        ProductDetailDTO dto = new ProductDetailDTO();
        dto.setId(product.getId());
        dto.setName(product.getName());
        dto.setBrand(product.getBrand());
        dto.setPrice(product.getPrice());
        dto.setCategory(product.getCategory());
        dto.setReleaseDate(product.getReleaseDate());
        dto.setAvailable(product.isAvailable());
        dto.setStockQuantity(product.getStockQuantity());
        dto.setImageName(product.getImageName());
        dto.setImageType(product.getImageType());
        dto.setImageUrl("/api/product/" + product.getId() + "/image");

        if (doc != null) {
            dto.setDescription(doc.getDescription() != null ? doc.getDescription() : product.getDescription());
            dto.setAttributes(doc.getAttributes() != null ? doc.getAttributes() : new LinkedHashMap<>());
            dto.setMetadata(doc.getMetadata() != null ? doc.getMetadata() : new LinkedHashMap<>());
            dto.setMedia(doc.getMedia() != null ? doc.getMedia() : new ArrayList<>());
            if (!dto.getMedia().isEmpty()) {
                ProductCatalogDocument.MediaAsset primary = dto.getMedia().stream()
                        .filter(ProductCatalogDocument.MediaAsset::isPrimary)
                        .findFirst()
                        .orElse(dto.getMedia().get(0));
                if (dto.getImageName() == null) dto.setImageName(primary.getFileName());
                if (dto.getImageType() == null) dto.setImageType(primary.getContentType());
            }
        } else {
            dto.setDescription(product.getDescription());
        }
        return dto;
    }
}
