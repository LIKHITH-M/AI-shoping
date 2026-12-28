package com.likhith.ecomproj.service;

import com.likhith.ecomproj.model.OrderPlacedEvent;
import com.likhith.ecomproj.model.ProcessedEvent;
import com.likhith.ecomproj.repo.ProcessedEventRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

import java.util.Date;

@Service
@Slf4j
public class EmailNotificationConsumer {

    static final String EMAIL_EVENT_TYPE = "ORDER_EMAIL_SENT";

    @Autowired
    private ResendEmailService resendEmailService;

    @Autowired(required = false)
    private ProcessedEventRepo processedEventRepo;

    @KafkaListener(topics = "order-events", groupId = "email-group", autoStartup = "${spring.kafka.listener.auto-startup:true}")
    public void handleOrderPlacedEvent(OrderPlacedEvent event) {
        if (event == null) {
            return;
        }

        String eventKey = (event.getEventId() != null && !event.getEventId().isBlank())
                ? event.getEventId()
                : event.getOrderId();

        if (processedEventRepo != null && eventKey != null
                && processedEventRepo.existsByEventIdAndEventType(eventKey, EMAIL_EVENT_TYPE)) {
            log.info("Idempotent email consumer: Event {} already processed for order {}, skipping duplicate email.",
                    eventKey, event.getOrderId());
            return;
        }

        log.info("EmailNotificationConsumer received event for order: {} | Recipient: {}", event.getOrderId(), event.getEmail());

        try {
            if (event.getEmail() != null && !event.getEmail().trim().isEmpty()) {
                String subject = "Order Confirmation - " + event.getOrderId();
                StringBuilder html = new StringBuilder();
                html.append("<h2>Order Confirmation</h2>");
                html.append("<p>Dear ").append(event.getUsername()).append(",</p>");
                html.append("<p>Thank you for your order!</p>");
                html.append("<p><strong>Order ID:</strong> ").append(event.getOrderId()).append("</p>");
                html.append("<p><strong>Total Amount:</strong> ₹").append(event.getTotalAmount()).append("</p>");

                String idempotencyKey = eventKey != null ? "order-email-" + eventKey : null;
                boolean accepted = resendEmailService.sendEmail(
                        event.getEmail().trim(), subject, html.toString(), idempotencyKey);
                if (accepted) {
                    log.info("Order confirmation email accepted for order: {}", event.getOrderId());
                    recordProcessedEmail(eventKey, event.getOrderId());
                } else {
                    log.warn("Order confirmation email rejected or failed for order: {}", event.getOrderId());
                }
            } else {
                log.info("No email address provided for order {}, skipping email notification.", event.getOrderId());
            }
        } catch (Exception e) {
            log.error("Failed to send order email notification for order {}: {}", event.getOrderId(), e.getMessage());
        }
    }

    private void recordProcessedEmail(String eventKey, String orderId) {
        if (processedEventRepo == null || eventKey == null) {
            return;
        }
        try {
            ProcessedEvent pe = new ProcessedEvent();
            pe.setEventId(eventKey);
            pe.setEventType(EMAIL_EVENT_TYPE);
            pe.setAggregateId(orderId);
            pe.setProcessedAt(new Date());
            processedEventRepo.save(pe);
        } catch (DataIntegrityViolationException dive) {
            log.debug("Concurrent duplicate email marker {} already recorded", eventKey);
        }
    }
}
