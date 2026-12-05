package com.events;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;

@Component
public class OrderIntegrations {

    @ApplicationModuleListener
    public void onModuleOrderPlaced(OrderPlacedEvent event) {
        System.out.println("Metrics: " + event.orderId());
    }

    @Scheduled(cron = "0 0 * * * *")
    @CacheEvict("orders")
    public void cleanupExpiredOrders() {
        System.out.println("Cleanup");
    }

    @KafkaListener(topics = "orders")
    @PreAuthorize("hasRole('SYSTEM')")
    public void consumeOrderMessage(String payload) {
        System.out.println(payload);
    }
}
