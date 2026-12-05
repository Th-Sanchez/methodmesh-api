package com.acme.core.service;

import org.springframework.stereotype.Service;

@Service
public class EmailNotificationSender implements NotificationSender {

    @Override
    public void send(String recipient, String message) {
        System.out.println("EMAIL to " + recipient + ": " + message);
    }
}
