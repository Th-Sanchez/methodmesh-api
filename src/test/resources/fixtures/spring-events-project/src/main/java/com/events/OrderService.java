package com.events;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    private final ApplicationEventPublisher eventPublisher;

    public OrderService(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public OrderPlacedEvent placeOrder(String orderId, int amountCents) {
        OrderPlacedEvent event = new OrderPlacedEvent(orderId, amountCents);
        eventPublisher.publishEvent(event);
        return event;
    }

    @Transactional(readOnly = true)
    public String summarize(OrderPlacedEvent event) {
        return event.orderId();
    }
}
