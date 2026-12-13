package com.likhith.ecomproj.service;

import com.likhith.ecomproj.config.AiProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-user sliding-window rate limiter protecting Groq / Gemini free-tier AI and Voice endpoints.
 */
@Service
public class AiRateLimiterService {

    @Autowired
    private AiProperties aiProperties;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public static class RateLimitExceededException extends RuntimeException {
        public RateLimitExceededException(String message) {
            super(message);
        }
    }

    public void checkChatLimit(String username) {
        enforce("chat:" + username, Math.max(1, aiProperties.getRateLimit().getChatRequestsPerMinute()));
    }

    public void checkVoiceLimit(String username) {
        enforce("voice:" + username, Math.max(1, aiProperties.getRateLimit().getVoiceRequestsPerMinute()));
    }

    private void enforce(String key, int maxPerMinute) {
        long now = System.currentTimeMillis();
        long windowStart = now - 60_000L;
        Deque<Long> timestamps = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst() < windowStart) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxPerMinute) {
                throw new RateLimitExceededException(
                        "AI rate limit exceeded (" + maxPerMinute + " requests/minute). Please wait a moment and try again.");
            }
            timestamps.addLast(now);
        }
    }
}
