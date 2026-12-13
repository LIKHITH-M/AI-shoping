package com.likhith.ecomproj.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
@ConfigurationProperties(prefix = "app.ai")
@Data
public class AiProperties {

    private boolean enabled = true;

    private Groq groq = new Groq();
    private Gemini gemini = new Gemini();
    private OpenRouter openrouter = new OpenRouter();
    private RateLimit rateLimit = new RateLimit();

    private int maxRetries = 2;
    private long initialBackoffMs = 500;
    private int maxContextTurns = 10;
    private long maxAudioBytes = 10 * 1024 * 1024; // 10 MB

    @Data
    public static class Groq {
        private String apiKey = "";
        private String baseUrl = "https://api.groq.com/openai";
        private String chatModel = "openai/gpt-oss-20b";
        private List<String> allowedModels = List.of(
                "openai/gpt-oss-20b",
                "openai/gpt-oss-120b",
                "qwen/qwen3.8-27b"
        );
        private String sttModel = "whisper-large-v3-turbo";
        private int timeoutMs = 20000;
    }

    @Data
    public static class Gemini {
        private String apiKey = "";
        private String embeddingModel = "gemini-embedding-001";
        private String modelVersion = "v1-768";
        private int dimensions = 768;
        private int batchSize = 10;
    }

    @Data
    public static class OpenRouter {
        private boolean enabled = false;
        private String apiKey = "";
        private String baseUrl = "https://openrouter.ai/api";
        private String model = "";
    }

    @Data
    public static class RateLimit {
        private int chatRequestsPerMinute = 20;
        private int voiceRequestsPerMinute = 10;
    }
}
