package com.likhith.ecomproj.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * Email service using Resend HTTP API.
 *
 * Render free tier blocks all SMTP ports (25, 465, 587).
 * Resend uses HTTPS (port 443) which is not blocked.
 */
@Service
@Slf4j
public class ResendEmailService {

    private static final String DEFAULT_RESEND_API_URL = "https://api.resend.com/emails";

    private final HttpClient httpClient;
    private final String resendApiUrl;

    @Value("${RESEND_API_KEY:}")
    private String apiKey;

    @Value("${RESEND_FROM_EMAIL:onboarding@resend.dev}")
    private String fromEmail;

    @Autowired
    public ResendEmailService() {
        this(HttpClient.newHttpClient(), DEFAULT_RESEND_API_URL);
    }

    /** Package-private constructor for deterministic unit testing with a local mock HTTP server. */
    ResendEmailService(HttpClient httpClient, String resendApiUrl, String apiKey, String fromEmail) {
        this(httpClient, resendApiUrl);
        this.apiKey = apiKey;
        this.fromEmail = fromEmail;
    }

    private ResendEmailService(HttpClient httpClient, String resendApiUrl) {
        this.httpClient = httpClient;
        this.resendApiUrl = resendApiUrl;
    }

    /**
     * Send an email via Resend HTTP API strictly to the specified recipient.
     * Never redirects customer emails to a fallback test inbox if delivery is rejected.
     *
     * @return true if Resend accepted the send request (HTTP 200/201), false otherwise.
     */
    public boolean sendEmail(String to, String subject, String htmlBody) {
        return sendEmail(to, subject, htmlBody, null);
    }

    /**
     * Send an email via Resend HTTP API with an optional Idempotency-Key header so retried
     * deliveries are safely deduplicated by Resend even if an HTTP response or offset ACK is lost.
     */
    public boolean sendEmail(String to, String subject, String htmlBody, String idempotencyKey) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            log.warn("RESEND_API_KEY is not configured; cannot send email.");
            return false;
        }
        if (to == null || to.trim().isEmpty()) {
            log.warn("Cannot send email: recipient address is missing.");
            return false;
        }

        return executeSend(to.trim(), subject, htmlBody, idempotencyKey);
    }

    private boolean executeSend(String recipient, String subject, String htmlBody, String idempotencyKey) {
        try {
            String jsonPayload = String.format(
                "{\"from\":\"%s\",\"to\":[\"%s\"],\"subject\":\"%s\",\"html\":\"%s\"}",
                escapeJson(fromEmail),
                escapeJson(recipient),
                escapeJson(subject),
                escapeJson(htmlBody)
            );

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(resendApiUrl))
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .header("Content-Type", "application/json");
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                reqBuilder.header("Idempotency-Key", idempotencyKey.trim());
            }
            HttpRequest request = reqBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200 || response.statusCode() == 201) {
                log.info("Resend API accepted email for recipient: {} (status={})", recipient, response.statusCode());
                return true;
            } else {
                log.warn("Resend API rejected email for recipient: {} (status={}, body={})",
                        recipient, response.statusCode(), response.body());
                return false;
            }
        } catch (Exception e) {
            log.error("Resend email request failed for recipient {}: {}", recipient, e.getMessage());
            return false;
        }
    }

    private String escapeJson(String value) {
        if (value == null) return "";
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
