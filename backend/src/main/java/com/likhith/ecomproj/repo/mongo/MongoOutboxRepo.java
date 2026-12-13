package com.likhith.ecomproj.repo.mongo;

import com.likhith.ecomproj.model.mongo.MongoOutboxEvent;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface MongoOutboxRepo extends MongoRepository<MongoOutboxEvent, String> {

    List<MongoOutboxEvent> findByStatusAndRetryCountLessThanOrderByCreatedAtAsc(String status, int maxRetries);
}
