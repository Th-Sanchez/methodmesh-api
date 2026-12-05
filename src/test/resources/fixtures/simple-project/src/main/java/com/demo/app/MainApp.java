package com.demo.app;

import com.demo.service.OrderService;

public class MainApp {

    public static void main(String[] args) {
        OrderService orderService = new OrderService();
        String summary = orderService.processOrder("ORD-100", 3);
        System.out.println(summary);
    }
}
