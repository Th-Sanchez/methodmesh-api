package com.demo.model;

public class Receipt {

    private final String code;
    private final String formattedTotal;

    public Receipt(String code, String formattedTotal) {
        this.code = code;
        this.formattedTotal = formattedTotal;
    }

    public String render() {
        return code + ": " + formattedTotal;
    }
}
