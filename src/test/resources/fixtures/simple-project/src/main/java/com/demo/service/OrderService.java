package com.demo.service;

import com.demo.model.Receipt;
import java.util.List;

public class OrderService {

    private final PriceFormatter formatter = new PriceFormatter();

    public String processOrder(String orderCode, int quantity) {
        String label = formatter.format(formatter.normalizeCode(orderCode), quantity);
        Receipt receipt = new Receipt(orderCode, label);
        List<String> lines = List.of(receipt.render());
        return String.join("\n", lines);
    }
}
