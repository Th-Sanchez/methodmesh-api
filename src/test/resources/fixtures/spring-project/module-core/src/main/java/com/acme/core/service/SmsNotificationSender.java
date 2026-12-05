package com.acme.core.service;

import org.springframework.stereotype.Service;

@Service
public class SmsNotificationSender implements NotificationSender {

    @Override
    public void send(String recipient, String message) {
        System.out.println("SMS to " + recipient + ": " + message);
    }
}
