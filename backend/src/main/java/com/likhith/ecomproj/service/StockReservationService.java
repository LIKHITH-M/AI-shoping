package com.likhith.ecomproj.service;

import com.likhith.ecomproj.dto.CheckoutRequest;
import com.likhith.ecomproj.model.StockReservation;
import com.likhith.ecomproj.model.StockReservationStatus;
import com.likhith.ecomproj.repo.ProductRepo;
import com.likhith.ecomproj.repo.StockReservationRepo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Manages short-TTL atomic stock reservations so concurrent Razorpay checkouts
 * cannot oversell limited inventory while payment is in progress.
 */
@Service
@Slf4j
public class StockReservationService {

    @Autowired
    private StockReservationRepo stockReservationRepo;

    @Autowired
    private ProductRepo productRepo;

    @Autowired(required = false)
    private CacheManager cacheManager;

    @Value("${app.checkout.reservation-ttl-minutes:15}")
    private int reservationTtlMinutes = 15;

    /**
     * Atomically reserves stock for each item in an initiated payment order.
     * Rolls back all decrements if any product has insufficient stock.
     */
    @Transactional
    public void reserveStockForOrder(
            String username,
            String orderId,
            List<CheckoutRequest.CheckoutItem> items,
            BigDecimal expectedAmount,
            String currency) {

        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("Order ID is required to reserve stock");
        }
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("Items are required to reserve stock");
        }

        // Idempotent guard: if active reservations already exist for this orderId, do not double-reserve
        List<StockReservation> existing = stockReservationRepo.findByOrderIdAndStatus(orderId, StockReservationStatus.ACTIVE);
        if (!existing.isEmpty()) {
            return;
        }

        Date now = new Date();
        Date expiresAt = new Date(now.getTime() + reservationTtlMinutes * 60_000L);
        String normalizedCurrency = (currency != null && !currency.isBlank()) ? currency.trim().toUpperCase() : "INR";

        for (CheckoutRequest.CheckoutItem item : items) {
            if (item.getQuantity() <= 0) {
                throw new IllegalArgumentException("Invalid quantity for product ID " + item.getProductId());
            }
            int updated = productRepo.decrementStockAtomically(item.getProductId(), item.getQuantity());
            if (updated == 0) {
                throw new IllegalStateException("Insufficient stock to reserve product ID " + item.getProductId());
            }

            StockReservation reservation = new StockReservation();
            reservation.setOrderId(orderId);
            reservation.setUsername(username);
            reservation.setProductId(item.getProductId());
            reservation.setQuantity(item.getQuantity());
            reservation.setExpectedAmount(expectedAmount);
            reservation.setCurrency(normalizedCurrency);
            reservation.setStatus(StockReservationStatus.ACTIVE);
            reservation.setCreatedAt(now);
            reservation.setExpiresAt(expiresAt);
            stockReservationRepo.save(reservation);

            evictProductCaches(item.getProductId());
        }

        log.info("Reserved stock for orderId={}, user={}, items={}, expiresAt={}", orderId, username, items.size(), expiresAt);
    }

    /**
     * Confirms active reservations during checkout, validating user ownership,
     * expected server-calculated amount, currency, items, and expiry.
     *
     * @return true if active reservations existed and were confirmed; false if none existed
     */
    @Transactional
    public boolean confirmReservations(
            String orderId,
            String username,
            BigDecimal serverAmount,
            String currency,
            List<CheckoutRequest.CheckoutItem> items) {
        if (orderId == null || orderId.isBlank()) {
            return false;
        }

        List<StockReservation> activeReservations = stockReservationRepo.findByOrderIdAndStatus(
                orderId.trim(), StockReservationStatus.ACTIVE);

        if (activeReservations.isEmpty()) {
            return false;
        }

        Date now = new Date();
        String normalizedCurrency = (currency != null && !currency.isBlank()) ? currency.trim().toUpperCase() : "INR";

        for (StockReservation res : activeReservations) {
            if (!res.getUsername().equals(username)) {
                throw new SecurityException("Order reservation belongs to a different user");
            }
            if (res.getExpiresAt().before(now)) {
                expireReservationsForOrder(activeReservations);
                throw new IllegalStateException("Payment reservation has expired. Please initiate checkout again.");
            }
            if (res.getExpectedAmount() != null && res.getExpectedAmount().compareTo(serverAmount) != 0) {
                throw new SecurityException("Order total mismatch against reserved payment amount");
            }
            if (!res.getCurrency().equalsIgnoreCase(normalizedCurrency)) {
                throw new SecurityException("Order currency mismatch against reserved payment currency");
            }
        }

        if (items == null || items.size() != activeReservations.size()) {
            throw new SecurityException("Checkout items do not match reserved payment order items");
        }
        for (CheckoutRequest.CheckoutItem item : items) {
            boolean matched = activeReservations.stream()
                    .anyMatch(r -> r.getProductId() == item.getProductId() && r.getQuantity() == item.getQuantity());
            if (!matched) {
                throw new SecurityException("Checkout item mismatch for product ID " + item.getProductId());
            }
        }

        for (StockReservation res : activeReservations) {
            res.setStatus(StockReservationStatus.CONFIRMED);
            stockReservationRepo.save(res);
        }

        log.info("Confirmed {} stock reservation(s) for orderId={}", activeReservations.size(), orderId);
        return true;
    }

    /**
     * Releases active reservations (e.g. cancelled/failed payment) and restores stock atomically.
     */
    @Transactional
    public void releaseReservations(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }
        List<StockReservation> active = stockReservationRepo.findByOrderIdAndStatus(orderId.trim(), StockReservationStatus.ACTIVE);
        List<Integer> touchedIds = new ArrayList<>();
        for (StockReservation res : active) {
            productRepo.incrementStockAtomically(res.getProductId(), res.getQuantity());
            res.setStatus(StockReservationStatus.RELEASED);
            stockReservationRepo.save(res);
            touchedIds.add(res.getProductId());
        }
        schedulePostCommitEviction(touchedIds);
    }

    /**
     * Periodically expires stale reservations whose payment window elapsed and restores stock.
     */
    @Scheduled(fixedDelay = 60000)
    @Transactional
    public void expireStaleReservations() {
        List<StockReservation> expired = stockReservationRepo.findByStatusAndExpiresAtBefore(
                StockReservationStatus.ACTIVE, new Date());
        if (expired.isEmpty()) {
            return;
        }
        expireReservationsForOrder(expired);
        log.info("Expired {} stale stock reservation(s) and restored inventory", expired.size());
    }

    private void expireReservationsForOrder(List<StockReservation> reservations) {
        List<Integer> touchedIds = new ArrayList<>();
        for (StockReservation res : reservations) {
            productRepo.incrementStockAtomically(res.getProductId(), res.getQuantity());
            res.setStatus(StockReservationStatus.EXPIRED);
            stockReservationRepo.save(res);
            touchedIds.add(res.getProductId());
        }
        schedulePostCommitEviction(touchedIds);
    }

    private void schedulePostCommitEviction(List<Integer> productIds) {
        if (productIds.isEmpty()) {
            return;
        }
        List<Integer> copy = List.copyOf(productIds);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    copy.forEach(StockReservationService.this::evictProductCaches);
                }
            });
        } else {
            copy.forEach(this::evictProductCaches);
        }
    }

    public void evictProductCaches(int productId) {
        if (cacheManager == null) {
            return;
        }
        try {
            Cache productsCache = cacheManager.getCache("products");
            if (productsCache != null) {
                productsCache.evict("all");
            }
            Cache productCache = cacheManager.getCache("product");
            if (productCache != null) {
                productCache.evict(productId);
            }
            Cache detailCache = cacheManager.getCache("product_detail");
            if (detailCache != null) {
                detailCache.evict(productId);
            }
        } catch (Exception e) {
            log.warn("Non-fatal cache eviction failure for product {}: {}", productId, e.getMessage());
        }
    }
}
