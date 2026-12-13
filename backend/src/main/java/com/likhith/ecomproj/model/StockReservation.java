package com.likhith.ecomproj.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.Date;

/**
 * Short-TTL stock reservation created during payment initiation (e.g., Razorpay create-order)
 * to prevent concurrent overselling while the customer completes payment.
 */
@Entity
@Table(name = "stock_reservations", indexes = {
    @Index(name = "idx_res_order_id", columnList = "orderId"),
    @Index(name = "idx_res_status_expires", columnList = "status,expiresAt"),
    @Index(name = "idx_res_username", columnList = "username")
})
@NoArgsConstructor
@AllArgsConstructor
@Data
public class StockReservation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String orderId;

    @Column(nullable = false)
    private String username;

    @Column(nullable = false)
    private int productId;

    @Column(nullable = false)
    private int quantity;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal expectedAmount;

    @Column(nullable = false, length = 10)
    private String currency = "INR";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private StockReservationStatus status = StockReservationStatus.ACTIVE;

    @Temporal(TemporalType.TIMESTAMP)
    @Column(nullable = false)
    private Date expiresAt;

    @Temporal(TemporalType.TIMESTAMP)
    @Column(nullable = false)
    private Date createdAt = new Date();
}
