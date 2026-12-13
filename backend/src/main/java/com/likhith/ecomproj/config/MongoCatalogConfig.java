package com.likhith.ecomproj.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.index.WildcardIndex;

import java.util.List;

/**
 * Configures MongoDB schema validation ($jsonSchema) and indexes for product_catalog
 * and related collections without failing app startup if MongoDB is temporarily offline.
 */
@Configuration
@ConditionalOnProperty(name = "app.mongodb.enabled", havingValue = "true")
@Slf4j
public class MongoCatalogConfig {

    @Autowired
    private MongoTemplate mongoTemplate;

    @PostConstruct
    public void ensureValidationAndIndexes() {
        try {
            Document schemaValidator = new Document("$jsonSchema", new Document()
                    .append("bsonType", "object")
                    .append("required", List.of("productId", "category", "description", "schemaVersion"))
                    .append("properties", new Document()
                            .append("productId", new Document("bsonType", List.of("int", "long")))
                            .append("name", new Document("bsonType", "string"))
                            .append("brand", new Document("bsonType", "string"))
                            .append("category", new Document("bsonType", "string"))
                            .append("description", new Document("bsonType", "string"))
                            .append("attributes", new Document("bsonType", "object"))
                            .append("metadata", new Document("bsonType", "object"))
                            .append("media", new Document("bsonType", "array"))
                            .append("schemaVersion", new Document("bsonType", "int"))
                    ));

            if (!mongoTemplate.collectionExists("product_catalog")) {
                mongoTemplate.executeCommand(new Document("create", "product_catalog")
                        .append("validator", schemaValidator)
                        .append("validationLevel", "moderate")
                        .append("validationAction", "error"));
            } else {
                mongoTemplate.executeCommand(new Document("collMod", "product_catalog")
                        .append("validator", schemaValidator)
                        .append("validationLevel", "moderate")
                        .append("validationAction", "error"));
            }

            IndexOperations catalogIdx = mongoTemplate.indexOps("product_catalog");
            catalogIdx.ensureIndex(new Index().on("productId", Sort.Direction.ASC).unique());
            catalogIdx.ensureIndex(new Index().on("category", Sort.Direction.ASC));
            catalogIdx.ensureIndex(new Index().on("brand", Sort.Direction.ASC));
            // Spring Data WildcardIndex appends ".$**" automatically.
            catalogIdx.ensureIndex(new WildcardIndex("attributes"));

            log.info("MongoDB product_catalog schema validation and indexes verified");
        } catch (Exception e) {
            log.warn("MongoDB schema/index initialization skipped (MongoDB may be offline): {}", e.getMessage());
        }
    }
}
