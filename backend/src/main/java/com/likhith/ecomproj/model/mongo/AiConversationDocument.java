package com.likhith.ecomproj.model.mongo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Stores per-user AI shopping conversation history in MongoDB with strict ownership enforcement.
 */
@Document(collection = "ai_conversations")
@CompoundIndex(name = "idx_user_updated", def = "{'username': 1, 'updatedAt': -1}")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AiConversationDocument {

    @Id
    private String id;

    @Indexed(unique = true)
    private String conversationId;

    @Indexed
    private String username;

    private String title;

    private List<ConversationTurn> messages = new ArrayList<>();

    private Date createdAt = new Date();

    private Date updatedAt = new Date();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConversationTurn {
        private String role; // user, assistant
        private String content;
        private List<Integer> productIds = new ArrayList<>();
        private Date timestamp = new Date();
    }
}
