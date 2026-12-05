package com.acme.core.service;

public interface NotificationSender {

    void send(String recipient, String message);
}
