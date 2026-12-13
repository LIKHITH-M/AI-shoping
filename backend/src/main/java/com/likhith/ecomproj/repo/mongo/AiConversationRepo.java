package com.likhith.ecomproj.repo.mongo;

import com.likhith.ecomproj.model.mongo.AiConversationDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface AiConversationRepo extends MongoRepository<AiConversationDocument, String> {

    Optional<AiConversationDocument> findByConversationIdAndUsername(String conversationId, String username);

    List<AiConversationDocument> findByUsernameOrderByUpdatedAtDesc(String username);

    void deleteByConversationIdAndUsername(String conversationId, String username);
}
