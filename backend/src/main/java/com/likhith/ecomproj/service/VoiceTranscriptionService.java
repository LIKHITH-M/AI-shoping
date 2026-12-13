package com.likhith.ecomproj.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.likhith.ecomproj.config.AiProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Direct Spring Boot speech-to-text service calling Groq's OpenAI-compatible
 * `whisper-large-v3-turbo` transcription endpoint.
 * Guarantees temporary audio files are deleted immediately after processing.
 */
@Service
@Slf4j
public class VoiceTranscriptionService {

    private static final Set<String> ALLOWED_AUDIO_TYPES = Set.of(
            "audio/webm", "video/webm", "audio/ogg", "audio/wav", "audio/x-wav",
            "audio/mpeg", "audio/mp3", "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/flac"
    );

    @Autowired
    private AiProperties aiProperties;

    @Autowired
    @Qualifier("groqRestClient")
    private RestClient groqRestClient;

    @Autowired
    private AiRateLimiterService rateLimiterService;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    public record TranscriptionResult(String text, String model, long durationMs) {}

    public TranscriptionResult transcribe(String username, MultipartFile audioFile) throws IOException {
        if (username == null || username.isBlank()) {
            throw new SecurityException("Authenticated user required for voice transcription");
        }
        rateLimiterService.checkVoiceLimit(username);

        validateAudio(audioFile);

        String apiKey = aiProperties.getGroq().getApiKey();
        if (!aiProperties.isEnabled() || apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Groq speech-to-text API key is not configured.");
        }

        String ext = inferExtension(audioFile.getOriginalFilename(), audioFile.getContentType());
        Path tempAudio = Files.createTempFile("voice-stt-", ext);
        long start = System.currentTimeMillis();
        Timer.Sample sample = meterRegistry != null ? Timer.start(meterRegistry) : null;

        try {
            audioFile.transferTo(tempAudio);
            String endpoint = normalizeBaseUrl(aiProperties.getGroq().getBaseUrl()) + "/v1/audio/transcriptions";
            String model = aiProperties.getGroq().getSttModel();

            String responseBody = postWithRetry(endpoint, apiKey.trim(), model, tempAudio);
            JsonNode json = objectMapper.readTree(responseBody);
            String transcript = json.path("text").asText("").trim();

            if (sample != null && meterRegistry != null) {
                sample.stop(meterRegistry.timer("ai.voice.transcription.latency", "status", "success"));
            }
            return new TranscriptionResult(transcript, model, System.currentTimeMillis() - start);
        } catch (Exception ex) {
            if (sample != null && meterRegistry != null) {
                sample.stop(meterRegistry.timer("ai.voice.transcription.latency", "status", "error"));
                meterRegistry.counter("ai.voice.transcription.failures").increment();
            }
            throw new IllegalStateException("Voice transcription failed: " + ex.getMessage(), ex);
        } finally {
            // Never permanently retain customer voice recordings
            try {
                Files.deleteIfExists(tempAudio);
            } catch (IOException cleanupEx) {
                log.warn("Could not delete temporary audio file {}: {}", tempAudio, cleanupEx.getMessage());
            }
        }
    }

    private String postWithRetry(String endpoint, String apiKey, String model, Path audioPath) {
        int maxRetries = Math.max(0, aiProperties.getMaxRetries());
        long backoffMs = Math.max(300, aiProperties.getInitialBackoffMs());
        Exception lastEx = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
                body.add("file", new FileSystemResource(audioPath));
                body.add("model", model);
                body.add("response_format", "json");

                return groqRestClient.post()
                        .uri(endpoint)
                        .header("Authorization", "Bearer " + apiKey)
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(body)
                        .retrieve()
                        .body(String.class);
            } catch (Exception ex) {
                lastEx = ex;
                boolean rateLimited = ex.getMessage() != null && ex.getMessage().contains("429");
                if (attempt < maxRetries) {
                    long sleepMs = backoffMs * (1L << attempt) * (rateLimited ? 2L : 1L);
                    log.warn("Groq STT attempt {}/{} failed: {}. Retrying in {}ms",
                            attempt + 1, maxRetries + 1, ex.getMessage(), sleepMs);
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new RuntimeException(lastEx != null ? lastEx.getMessage() : "Groq STT unavailable", lastEx);
    }

    void validateAudio(MultipartFile audioFile) {
        if (audioFile == null || audioFile.isEmpty()) {
            throw new IllegalArgumentException("Audio recording cannot be empty");
        }
        if (audioFile.getSize() > aiProperties.getMaxAudioBytes()) {
            throw new IllegalArgumentException("Audio file exceeds maximum size of "
                    + (aiProperties.getMaxAudioBytes() / (1024 * 1024)) + " MB");
        }
        String ct = audioFile.getContentType();
        if (ct != null && !ct.isBlank()) {
            String baseType = ct.split(";")[0].trim().toLowerCase(Locale.ROOT);
            if (!ALLOWED_AUDIO_TYPES.contains(baseType)) {
                throw new IllegalArgumentException("Unsupported audio format: " + baseType);
            }
        }
    }

    private String inferExtension(String filename, String contentType) {
        if (filename != null && filename.contains(".")) {
            String ext = filename.substring(filename.lastIndexOf('.')).toLowerCase(Locale.ROOT);
            if (ext.matches("\\.(webm|ogg|wav|mp3|mp4|m4a|flac)")) {
                return ext;
            }
        }
        if (contentType != null) {
            if (contentType.contains("wav")) return ".wav";
            if (contentType.contains("ogg")) return ".ogg";
            if (contentType.contains("mpeg") || contentType.contains("mp3")) return ".mp3";
            if (contentType.contains("mp4") || contentType.contains("m4a")) return ".m4a";
        }
        return ".webm";
    }

    private String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl.trim().replaceAll("/+$", "");
        if (trimmed.endsWith("/v1")) {
            return trimmed.substring(0, trimmed.length() - 3);
        }
        return trimmed;
    }
}
