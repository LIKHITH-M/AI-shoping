package com.likhith.ecomproj.service;

import com.likhith.ecomproj.config.AiProperties;
import com.likhith.ecomproj.model.mongo.AiConversationDocument;
import com.likhith.ecomproj.repo.mongo.AiConversationRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages per-user AI conversation history in MongoDB (`ai_conversations`) with strict
 * username ownership checks and an in-memory fallback when MongoDB is disabled.
 */
@Service
@Slf4j
public class AiConversationService {

    @Autowired(required = false)
    private AiConversationRepo conversationRepo;

    @Autowired
    private AiProperties aiProperties;

    private final Map<String, AiConversationDocument> fallbackStore = new ConcurrentHashMap<>();

    public AiConversationDocument getOrCreateConversation(String username, String conversationId, String initialTitle) {
        if (username == null || username.isBlank()) {
            throw new SecurityException("Authenticated user required for AI conversation");
        }
        String convId = (conversationId != null && !conversationId.isBlank())
                ? conversationId.trim()
                : UUID.randomUUID().toString();

        if (conversationRepo != null) {
            Optional<AiConversationDocument> existing = conversationRepo.findByConversationIdAndUsername(convId, username);
            if (existing.isPresent()) {
                return existing.get();
            }
            // Prevent accessing another user's conversationId
            AiConversationDocument doc = new AiConversationDocument();
            doc.setConversationId(convId);
            doc.setUsername(username);
            doc.setTitle(truncateTitle(initialTitle));
            doc.setCreatedAt(new Date());
            doc.setUpdatedAt(new Date());
            return conversationRepo.save(doc);
        }

        AiConversationDocument existing = fallbackStore.get(convId);
        if (existing != null) {
            if (!username.equals(existing.getUsername())) {
                throw new SecurityException("Access denied to conversation");
            }
            return existing;
        }
        AiConversationDocument doc = new AiConversationDocument();
        doc.setConversationId(convId);
        doc.setUsername(username);
        doc.setTitle(truncateTitle(initialTitle));
        fallbackStore.put(convId, doc);
        return doc;
    }

    public List<AiConversationDocument> listUserConversations(String username) {
        if (conversationRepo != null) {
            return conversationRepo.findByUsernameOrderByUpdatedAtDesc(username);
        }
        return fallbackStore.values().stream()
                .filter(c -> username.equals(c.getUsername()))
                .sorted((a, b) -> b.getUpdatedAt().compareTo(a.getUpdatedAt()))
                .toList();
    }

    public AiConversationDocument getUserConversation(String username, String conversationId) {
        if (conversationRepo != null) {
            return conversationRepo.findByConversationIdAndUsername(conversationId, username).orElse(null);
        }
        AiConversationDocument doc = fallbackStore.get(conversationId);
        if (doc != null && !username.equals(doc.getUsername())) {
            throw new SecurityException("Access denied to conversation");
        }
        return doc;
    }

    public void appendTurn(
            AiConversationDocument doc,
            String userMessage,
            String assistantMessage,
            List<Integer> productIds) {

        if (doc.getMessages() == null) {
            doc.setMessages(new ArrayList<>());
        }
        doc.getMessages().add(new AiConversationDocument.ConversationTurn("user", userMessage, List.of(), new Date()));
        doc.getMessages().add(new AiConversationDocument.ConversationTurn(
                "assistant",
                assistantMessage,
                productIds != null ? productIds : List.of(),
                new Date()
        ));

        int maxMessages = Math.max(4, aiProperties.getMaxContextTurns() * 2);
        if (doc.getMessages().size() > maxMessages) {
            doc.setMessages(new ArrayList<>(doc.getMessages().subList(doc.getMessages().size() - maxMessages, doc.getMessages().size())));
        }
        doc.setUpdatedAt(new Date());

        if (conversationRepo != null) {
            conversationRepo.save(doc);
        } else {
            fallbackStore.put(doc.getConversationId(), doc);
        }
    }

    public void deleteConversation(String username, String conversationId) {
        if (conversationRepo != null) {
            conversationRepo.deleteByConversationIdAndUsername(conversationId, username);
        } else {
            AiConversationDocument doc = fallbackStore.get(conversationId);
            if (doc != null && username.equals(doc.getUsername())) {
                fallbackStore.remove(conversationId);
            }
        }
    }

    private String truncateTitle(String text) {
        if (text == null || text.isBlank()) {
            return "AI Shopping Session";
        }
        String clean = text.trim().replaceAll("\\s+", " ");
        return clean.length() <= 60 ? clean : clean.substring(0, 57) + "...";
    }
}
