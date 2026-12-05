package com.acme.core.model;

import lombok.Data;

@Data
public class User {

    private Long id;
    private String email;
    private UserProfile profile;
}
