package com.events;

import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class OrderAuditListener {

    @Async
    @TransactionalEventListener
    public void onOrderPlaced(OrderPlacedEvent event) {
        recordAudit(event.orderId());
    }

    private void recordAudit(String orderId) {
        System.out.println("Audit: " + orderId);
    }
}
