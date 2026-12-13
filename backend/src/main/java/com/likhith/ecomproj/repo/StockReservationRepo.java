package com.likhith.ecomproj.repo;

import com.likhith.ecomproj.model.StockReservation;
import com.likhith.ecomproj.model.StockReservationStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Date;
import java.util.List;

public interface StockReservationRepo extends JpaRepository<StockReservation, Long> {

    List<StockReservation> findByOrderIdAndStatus(String orderId, StockReservationStatus status);

    List<StockReservation> findByOrderId(String orderId);

    List<StockReservation> findByStatusAndExpiresAtBefore(StockReservationStatus status, Date cutoff);

    long countByStatus(StockReservationStatus status);
}
