package com.likhith.ecomproj.model.mongo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;
import java.util.UUID;

/**
 * MongoDB-side Outbox for reliable event publishing when authoritative descriptive
 * product data or specifications are updated in MongoDB without cross-DB 2PC.
 */
@Document(collection = "mongo_outbox_events")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MongoOutboxEvent {

    @Id
    private String id;

    @Indexed(unique = true)
    private String eventId = UUID.randomUUID().toString();

    private String eventType;

    private int schemaVersion = 1;

    private Integer productId;

    private String payload;

    @Indexed
    private String status = "PENDING"; // PENDING, PUBLISHED, FAILED

    private int retryCount = 0;

    private Date createdAt = new Date();

    private Date processedAt;
}
