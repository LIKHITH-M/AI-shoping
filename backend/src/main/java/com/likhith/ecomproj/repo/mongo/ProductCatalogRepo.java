package com.likhith.ecomproj.repo.mongo;

import com.likhith.ecomproj.model.mongo.ProductCatalogDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface ProductCatalogRepo extends MongoRepository<ProductCatalogDocument, String> {

    Optional<ProductCatalogDocument> findByProductId(Integer productId);

    List<ProductCatalogDocument> findByProductIdIn(List<Integer> productIds);

    void deleteByProductId(Integer productId);

    List<ProductCatalogDocument> findByCategoryIgnoreCase(String category);
}
