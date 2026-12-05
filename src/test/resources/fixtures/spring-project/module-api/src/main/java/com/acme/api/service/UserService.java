package com.acme.api.service;

import com.acme.core.dto.TokenResponse;

public interface UserService {

    TokenResponse authenticate(String email);
}
