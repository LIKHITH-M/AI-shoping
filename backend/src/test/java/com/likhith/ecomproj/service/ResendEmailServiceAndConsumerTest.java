package com.likhith.ecomproj.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.likhith.ecomproj.model.OrderPlacedEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ResendEmailServiceAndConsumerTest {

    private HttpServer server;
    private final AtomicInteger statusToReturn = new AtomicInteger(200);
    private final List<String> capturedBodies = new CopyOnWriteArrayList<>();

    private ListAppender<ILoggingEvent> resendLogs;
    private ListAppender<ILoggingEvent> consumerLogs;

    @BeforeEach
    void setUp() throws IOException {
        capturedBodies.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/emails", exchange -> {
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            capturedBodies.add(new String(bodyBytes, StandardCharsets.UTF_8));
            int code = statusToReturn.get();
            byte[] resp = (code == 200 || code == 201)
                    ? "{\"id\":\"email_123\"}".getBytes(StandardCharsets.UTF_8)
                    : "{\"message\":\"Domain not verified\",\"statusCode\":403}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        resendLogs = attachAppender(ResendEmailService.class);
        consumerLogs = attachAppender(EmailNotificationConsumer.class);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        detachAppender(ResendEmailService.class, resendLogs);
        detachAppender(EmailNotificationConsumer.class, consumerLogs);
    }

    @Test
    void rejectedOrderEmail_doesNotSendToAnotherAddressAndLogsNoSuccess() throws Exception {
        statusToReturn.set(403);
        EmailNotificationConsumer consumer = createConsumerWithMockEndpoint();

        OrderPlacedEvent fakeOrder = fakeOrder("ORD-FAKE-403", "customer@example.com", "1999.00");

        consumer.handleOrderPlacedEvent(fakeOrder);

        // Must attempt ONLY once to the customer's address — never fallback to a test inbox
        assertEquals(1, capturedBodies.size(), "Must not retry or redirect to another address on rejection");
        assertTrue(capturedBodies.get(0).contains("\"to\":[\"customer@example.com\"]"));

        List<String> allLogs = collectFormattedLogs();
        assertTrue(allLogs.stream().anyMatch(m -> m.toLowerCase().contains("rejected")),
                "Expected rejection log entry");
        assertTrue(allLogs.stream().noneMatch(m -> {
            String lower = m.toLowerCase();
            return lower.contains("accepted") || lower.contains("successfully") || lower.contains("delivered");
        }), "Must not log success/accepted/delivered when Resend rejects the email");
    }

    @Test
    void acceptedOrderEmail_logsAcceptedNotDelivered() throws Exception {
        statusToReturn.set(201);
        EmailNotificationConsumer consumer = createConsumerWithMockEndpoint();

        OrderPlacedEvent fakeOrder = fakeOrder("ORD-FAKE-201", "customer@example.com", "2499.00");

        consumer.handleOrderPlacedEvent(fakeOrder);

        assertEquals(1, capturedBodies.size());
        assertTrue(capturedBodies.get(0).contains("\"to\":[\"customer@example.com\"]"));

        List<String> allLogs = collectFormattedLogs();
        assertTrue(allLogs.stream().anyMatch(m -> m.toLowerCase().contains("accepted")),
                "Expected 'accepted' log entry when Resend returns HTTP 201");
        assertTrue(allLogs.stream().noneMatch(m -> m.toLowerCase().contains("delivered")),
                "Must log 'accepted', not 'delivered'");
    }

    @Test
    void blankRecipient_skipsSendWithoutFallback() throws Exception {
        EmailNotificationConsumer consumer = createConsumerWithMockEndpoint();

        OrderPlacedEvent fakeOrder = fakeOrder("ORD-FAKE-EMPTY", "   ", "999.00");

        consumer.handleOrderPlacedEvent(fakeOrder);

        assertTrue(capturedBodies.isEmpty(), "Blank recipient must not send or fall back to another inbox");
        List<String> allLogs = collectFormattedLogs();
        assertTrue(allLogs.stream().noneMatch(m -> m.toLowerCase().contains("accepted") || m.toLowerCase().contains("successfully")));
    }

    private OrderPlacedEvent fakeOrder(String orderId, String email, String total) {
        OrderPlacedEvent event = new OrderPlacedEvent();
        event.setEventId("evt-" + orderId);
        event.setOrderId(orderId);
        event.setPaymentId("PAY-" + orderId);
        event.setUsername("fake_user");
        event.setEmail(email);
        event.setTotalAmount(new BigDecimal(total));
        event.setItems(List.of());
        return event;
    }

    private EmailNotificationConsumer createConsumerWithMockEndpoint() throws Exception {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/emails";
        ResendEmailService service = new ResendEmailService(
                HttpClient.newHttpClient(),
                url,
                "re_test_mock_key",
                "onboarding@resend.dev"
        );
        EmailNotificationConsumer consumer = new EmailNotificationConsumer();
        Field f = EmailNotificationConsumer.class.getDeclaredField("resendEmailService");
        f.setAccessible(true);
        f.set(consumer, service);
        return consumer;
    }

    private ListAppender<ILoggingEvent> attachAppender(Class<?> clazz) {
        Logger logger = (Logger) LoggerFactory.getLogger(clazz);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void detachAppender(Class<?> clazz, ListAppender<ILoggingEvent> appender) {
        if (appender != null) {
            Logger logger = (Logger) LoggerFactory.getLogger(clazz);
            logger.detachAppender(appender);
        }
    }

    private List<String> collectFormattedLogs() {
        List<String> out = new java.util.ArrayList<>();
        resendLogs.list.forEach(e -> out.add(e.getFormattedMessage()));
        consumerLogs.list.forEach(e -> out.add(e.getFormattedMessage()));
        return out;
    }
}
