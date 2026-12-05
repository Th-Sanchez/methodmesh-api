package com.acme.core.model;

public class UserProfile {

    private final String displayName;

    public UserProfile(String displayName) {
        this.displayName = displayName;
    }

    public String describe() {
        return "Profile<" + displayName + ">";
    }
}
