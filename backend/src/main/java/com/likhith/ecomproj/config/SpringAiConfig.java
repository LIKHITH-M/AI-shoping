package com.likhith.ecomproj.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.google.genai.GoogleGenAiEmbeddingConnectionDetails;
import org.springframework.ai.google.genai.text.GoogleGenAiTextEmbeddingModel;
import org.springframework.ai.google.genai.text.GoogleGenAiTextEmbeddingOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Configures Spring AI beans conditionally so the application starts cleanly and keeps
 * Traditional Shopping functional even when external free-tier AI API keys are not set.
 */
@Configuration
@Slf4j
public class SpringAiConfig {

    @Bean
    @Primary
    public ChatModel groqChatModel(AiProperties aiProperties) {
        String key = aiProperties.getGroq().getApiKey();
        if (!aiProperties.isEnabled() || key == null || key.isBlank()) {
            log.info("GROQ_API_KEY not configured; AI chat will use deterministic catalog search fallback.");
            return null;
        }
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(aiProperties.getGroq().getBaseUrl())
                .apiKey(key.trim())
                .build();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(aiProperties.getGroq().getChatModel())
                .temperature(0.2)
                .build();
        log.info("Configured Groq Spring AI ChatModel (default model: {})", aiProperties.getGroq().getChatModel());
        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(options)
                .build();
    }

    @Bean
    public ChatClient groqChatClient(ObjectProvider<ChatModel> chatModelProvider) {
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel == null) {
            return null;
        }
        return ChatClient.builder(chatModel).build();
    }

    @Bean
    public EmbeddingModel googleGenAiEmbeddingModel(AiProperties aiProperties) {
        String key = aiProperties.getGemini().getApiKey();
        if (!aiProperties.isEnabled() || key == null || key.isBlank()) {
            log.info("GEMINI_API_KEY not configured; vector embedding generation disabled until configured.");
            return null;
        }
        GoogleGenAiEmbeddingConnectionDetails conn = GoogleGenAiEmbeddingConnectionDetails.builder()
                .apiKey(key.trim())
                .build();
        GoogleGenAiTextEmbeddingOptions options = GoogleGenAiTextEmbeddingOptions.builder()
                .model(aiProperties.getGemini().getEmbeddingModel())
                .dimensions(aiProperties.getGemini().getDimensions())
                .build();
        log.info("Configured Google Gemini EmbeddingModel (model: {}, dims: {})",
                aiProperties.getGemini().getEmbeddingModel(), aiProperties.getGemini().getDimensions());
        return new GoogleGenAiTextEmbeddingModel(conn, options);
    }

    /**
     * Optional OpenRouter free-tier fallback ChatModel.
     * Never auto-switches to paid models: only enabled when OPENROUTER_ENABLED=true,
     * OPENROUTER_API_KEY is present, and the configured model is explicitly a free model (:free).
     */
    @Bean(name = "openRouterFallbackChatModel")
    public ChatModel openRouterFallbackChatModel(AiProperties aiProperties) {
        AiProperties.OpenRouter cfg = aiProperties.getOpenrouter();
        if (!cfg.isEnabled() || cfg.getApiKey() == null || cfg.getApiKey().isBlank()
                || cfg.getModel() == null || cfg.getModel().isBlank()) {
            return null;
        }
        if (!cfg.getModel().endsWith(":free")) {
            log.warn("Refusing OpenRouter fallback model '{}' because only ':free' tier models are permitted.", cfg.getModel());
            return null;
        }
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(cfg.getBaseUrl())
                .apiKey(cfg.getApiKey().trim())
                .build();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(cfg.getModel().trim())
                .temperature(0.2)
                .build();
        log.info("Configured OpenRouter free-tier fallback model: {}", cfg.getModel());
        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(options)
                .build();
    }

    @Bean(name = "groqRestClient")
    public RestClient groqRestClient(AiProperties aiProperties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        int timeoutMs = Math.max(2000, aiProperties.getGroq().getTimeoutMs());
        requestFactory.setConnectTimeout(timeoutMs);
        requestFactory.setReadTimeout(timeoutMs);
        return RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }
}
