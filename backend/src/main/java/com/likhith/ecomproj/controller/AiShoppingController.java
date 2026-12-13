package com.likhith.ecomproj.controller;

import com.likhith.ecomproj.config.AiProperties;
import com.likhith.ecomproj.dto.AiChatRequest;
import com.likhith.ecomproj.dto.AiShoppingResponse;
import com.likhith.ecomproj.model.CartItem;
import com.likhith.ecomproj.model.mongo.AiConversationDocument;
import com.likhith.ecomproj.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
public class AiShoppingController {

    @Autowired
    private AiShoppingService aiShoppingService;

    @Autowired
    private AiConversationService conversationService;

    @Autowired
    private VoiceTranscriptionService voiceTranscriptionService;

    @Autowired
    private BudgetOptimizationService budgetOptimizationService;

    @Autowired
    private CartService cartService;

    @Autowired
    private AiProperties aiProperties;

    @GetMapping("/models")
    public ResponseEntity<Map<String, Object>> getAvailableModels() {
        return ResponseEntity.ok(Map.of(
                "defaultModel", aiProperties.getGroq().getChatModel(),
                "allowedModels", aiProperties.getGroq().getAllowedModels(),
                "sttModel", aiProperties.getGroq().getSttModel(),
                "embeddingModel", aiProperties.getGemini().getEmbeddingModel()
        ));
    }

    @PostMapping("/chat")
    public ResponseEntity<AiShoppingResponse> chat(@RequestBody AiChatRequest request) {
        String username = currentUsername();
        return ResponseEntity.ok(aiShoppingService.chat(username, request));
    }

    @PostMapping("/voice/transcribe")
    public ResponseEntity<VoiceTranscriptionService.TranscriptionResult> transcribeVoice(
            @RequestPart("audio") MultipartFile audio) throws IOException {
        String username = currentUsername();
        return ResponseEntity.ok(voiceTranscriptionService.transcribe(username, audio));
    }

    @PostMapping("/compare")
    public ResponseEntity<AiShoppingResponse.ComparisonMatrix> compareProducts(
            @RequestBody List<Integer> productIds) {
        return ResponseEntity.ok(aiShoppingService.compareProductsDirect(productIds));
    }

    @PostMapping("/optimize-bundle")
    public ResponseEntity<BudgetOptimizationService.BundleOptimizationResult> optimizeBundle(
            @RequestBody OptimizeBundleRequest request) {
        String username = currentUsername();
        return ResponseEntity.ok(budgetOptimizationService.optimizeBundle(
                request.maxBudget(),
                request.categories(),
                request.queryHint(),
                username
        ));
    }

    /**
     * Explicit user confirmation endpoint for AI-proposed cart additions.
     */
    @PostMapping("/cart/confirm")
    public ResponseEntity<CartItem> confirmAddToCart(@RequestBody ConfirmCartRequest request) {
        String username = currentUsername();
        if (request.productId() <= 0 || request.quantity() <= 0 || request.quantity() > 10) {
            throw new IllegalArgumentException("Invalid productId or quantity (1-10)");
        }
        return ResponseEntity.ok(cartService.addToCart(username, request.productId(), request.quantity()));
    }

    @GetMapping("/conversations")
    public ResponseEntity<List<AiConversationDocument>> listConversations() {
        return ResponseEntity.ok(conversationService.listUserConversations(currentUsername()));
    }

    @GetMapping("/conversations/{conversationId}")
    public ResponseEntity<AiConversationDocument> getConversation(@PathVariable String conversationId) {
        AiConversationDocument doc = conversationService.getUserConversation(currentUsername(), conversationId);
        return doc != null ? ResponseEntity.ok(doc) : ResponseEntity.notFound().build();
    }

    @DeleteMapping("/conversations/{conversationId}")
    public ResponseEntity<Void> deleteConversation(@PathVariable String conversationId) {
        conversationService.deleteConversation(currentUsername(), conversationId);
        return ResponseEntity.ok().build();
    }

    private String currentUsername() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    public record OptimizeBundleRequest(BigDecimal maxBudget, List<String> categories, String queryHint) {}
    public record ConfirmCartRequest(int productId, int quantity) {}
}
