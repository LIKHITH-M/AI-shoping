package com.likhith.ecomproj.config;

import com.likhith.ecomproj.model.StockReservationStatus;
import com.likhith.ecomproj.repo.OutboxEventRepo;
import com.likhith.ecomproj.repo.StockReservationRepo;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Registers operational gauges for Transactional Outbox backlog and active stock reservations
 * exposed at `/actuator/prometheus`.
 */
@Component
public class ObservabilityMetricsBinder {

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private OutboxEventRepo outboxEventRepo;

    @Autowired
    private StockReservationRepo stockReservationRepo;

    @PostConstruct
    public void bindGauges() {
        Gauge.builder("outbox.pending.count", outboxEventRepo, repo -> {
            try {
                return repo.countByStatus("PENDING");
            } catch (Exception e) {
                return 0;
            }
        }).description("Number of PENDING outbox events awaiting Kafka publish").register(meterRegistry);

        Gauge.builder("outbox.failed.count", outboxEventRepo, repo -> {
            try {
                return repo.countByStatus("FAILED");
            } catch (Exception e) {
                return 0;
            }
        }).description("Number of FAILED outbox events").register(meterRegistry);

        Gauge.builder("stock.reservations.active", stockReservationRepo, repo -> {
            try {
                return repo.countByStatus(StockReservationStatus.ACTIVE);
            } catch (Exception e) {
                return 0;
            }
        }).description("Number of active short-TTL stock reservations").register(meterRegistry);
    }
}
