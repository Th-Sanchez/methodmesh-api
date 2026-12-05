package com.demo.service;

public class PriceFormatter {

    public String normalizeCode(String rawCode) {
        return rawCode.trim().toUpperCase();
    }

    public String format(String code) {
        return "[" + code + "]";
    }

    public String format(String code, int quantity) {
        return "[" + code + " x" + quantity + "]";
    }
}
