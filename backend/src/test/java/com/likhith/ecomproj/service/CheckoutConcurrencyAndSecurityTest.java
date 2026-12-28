package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.CheckoutRequest;
import com.likhith.ecomproj.model.*;
import com.likhith.ecomproj.repo.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class CheckoutConcurrencyAndSecurityTest {

    @Autowired
    private OrderService orderService;

    @Autowired
    private StockReservationService stockReservationService;

    @Autowired
    private StockReservationRepo stockReservationRepo;

    @Autowired
    private InventoryUpdateConsumer inventoryUpdateConsumer;

    @Autowired
    private ProductRepo productRepo;

    @Autowired
    private OrderRepo orderRepo;

    @Autowired
    private OutboxEventRepo outboxEventRepo;

    @Autowired
    private CartItemRepo cartItemRepo;

    @Autowired
    private ProcessedEventRepo processedEventRepo;

    private Product limitedProduct;

    @BeforeEach
    void setUp() {
        cartItemRepo.deleteAllInBatch();
        outboxEventRepo.deleteAllInBatch();
        orderRepo.deleteAllInBatch();
        stockReservationRepo.deleteAllInBatch();
        processedEventRepo.deleteAllInBatch();
        productRepo.deleteAllInBatch();

        limitedProduct = new Product();
        limitedProduct.setName("Limited Edition Mechanical Keyboard");
        limitedProduct.setBrand("Keychron");
        limitedProduct.setCategory("Keyboards");
        limitedProduct.setPrice(new BigDecimal("8500.00"));
        limitedProduct.setStockQuantity(2);
        limitedProduct.setAvailable(true);
        limitedProduct = productRepo.saveAndFlush(limitedProduct);
    }

    @Test
    @DisplayName("Concurrency: Parallel checkouts never oversell limited stock")
    void testConcurrentCheckoutsPreventOverselling() throws InterruptedException {
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threads);

        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger rejections = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    startGate.await();
                    CheckoutRequest req = new CheckoutRequest();
                    req.setOrderId("ord_concurrent_" + idx);
                    req.setPaymentId("PAY_MANUAL_CONC_" + idx);
                    req.setEmail("buyer" + idx + "@example.com");
                    req.setItems(List.of(new CheckoutRequest.CheckoutItem(limitedProduct.getId(), 1)));
                    orderService.checkout("buyer_" + idx, req);
                    successes.incrementAndGet();
                } catch (IllegalStateException ex) {
                    rejections.incrementAndGet();
                } catch (Exception ex) {
                    // Any unexpected exception fails assertion below
                    throw new RuntimeException(ex);
                } finally {
                    doneGate.countDown();
                }
            });
        }

        startGate.countDown();
        doneGate.await();
        pool.shutdown();

        Product reloaded = productRepo.findById(limitedProduct.getId()).orElseThrow();
        assertEquals(2, successes.get(), "Exactly 2 concurrent orders should succeed for stock=2");
        assertEquals(4, rejections.get(), "Remaining 4 concurrent orders must fail with insufficient stock");
        assertEquals(0, reloaded.getStockQuantity(), "Stock must never go negative");
        assertFalse(reloaded.isAvailable(), "Product must be marked unavailable when stock hits 0");
    }

    @Test
    @DisplayName("Reservation: Expired stock reservations release inventory back to catalog")
    void testExpiredReservationRestoresStock() {
        List<CheckoutRequest.CheckoutItem> items = List.of(
                new CheckoutRequest.CheckoutItem(limitedProduct.getId(), 2));

        stockReservationService.reserveStockForOrder(
                "alice", "rzp_ord_expire_1", items, new BigDecimal("17000.00"), "INR");

        Product duringReservation = productRepo.findById(limitedProduct.getId()).orElseThrow();
        assertEquals(0, duringReservation.getStockQuantity());

        // Force expiration timestamp into the past
        List<StockReservation> reservations = stockReservationRepo.findByOrderId("rzp_ord_expire_1");
        assertEquals(1, reservations.size());
        reservations.get(0).setExpiresAt(new Date(System.currentTimeMillis() - 60_000L));
        stockReservationRepo.saveAndFlush(reservations.get(0));

        stockReservationService.expireStaleReservations();

        Product afterExpiry = productRepo.findById(limitedProduct.getId()).orElseThrow();
        assertEquals(2, afterExpiry.getStockQuantity());
        assertTrue(afterExpiry.isAvailable());
        assertEquals(StockReservationStatus.EXPIRED,
                stockReservationRepo.findByOrderId("rzp_ord_expire_1").get(0).getStatus());
    }

    @Test
    @DisplayName("Reservation: Amount or user mismatch during confirmation is rejected")
    void testReservationConfirmationRejectsTampering() {
        List<CheckoutRequest.CheckoutItem> items = List.of(
                new CheckoutRequest.CheckoutItem(limitedProduct.getId(), 1));
        stockReservationService.reserveStockForOrder(
                "alice", "rzp_ord_tamper_1", items, new BigDecimal("8500.00"), "INR");

        assertThrows(SecurityException.class, () ->
                stockReservationService.confirmReservations(
                        "rzp_ord_tamper_1", "mallory", new BigDecimal("8500.00"), "INR", items));

        assertThrows(SecurityException.class, () ->
                stockReservationService.confirmReservations(
                        "rzp_ord_tamper_1", "alice", new BigDecimal("1.00"), "INR", items));
    }

    @Test
    @DisplayName("Security: Manual checkout is blocked when manualCheckoutEnabled is false")
    void testManualCheckoutBlockedWhenDisabled() {
        orderService.setManualCheckoutEnabled(false);
        try {
            CheckoutRequest req = new CheckoutRequest();
            req.setOrderId("ord_manual_prod");
            req.setPaymentId("PAY_MANUAL_PROD_1");
            req.setItems(List.of(new CheckoutRequest.CheckoutItem(limitedProduct.getId(), 1)));

            assertThrows(SecurityException.class, () -> orderService.checkout("alice", req));
        } finally {
            orderService.setManualCheckoutEnabled(true);
        }
    }

    @Test
    @DisplayName("Kafka: InventoryUpdateConsumer does not double-decrement when stockAlreadyDeducted is true")
    void testConsumerSkipsDoubleDecrement() {
        CheckoutRequest req = new CheckoutRequest();
        req.setOrderId("ord_no_double_dec");
        req.setPaymentId("PAY_MANUAL_NODBL_1");
        req.setItems(List.of(new CheckoutRequest.CheckoutItem(limitedProduct.getId(), 1)));
        orderService.checkout("alice", req);

        Product afterCheckout = productRepo.findById(limitedProduct.getId()).orElseThrow();
        assertEquals(1, afterCheckout.getStockQuantity());

        OrderPlacedEvent event = new OrderPlacedEvent();
        event.setEventId("evt_no_double_1");
        event.setOrderId("ord_no_double_dec");
        event.setUsername("alice");
        event.setStockAlreadyDeducted(true);
        event.setItems(List.of(new OrderPlacedEvent.OrderItem(
                limitedProduct.getId(), limitedProduct.getName(), 1, limitedProduct.getPrice())));

        inventoryUpdateConsumer.handleOrderPlacedEvent(event);

        Product afterConsumer = productRepo.findById(limitedProduct.getId()).orElseThrow();
        assertEquals(1, afterConsumer.getStockQuantity(), "Stock must remain 1 and not be decremented twice");
        assertTrue(processedEventRepo.existsByEventIdAndEventType("evt_no_double_1", "ORDER_PLACED"));
    }
}
