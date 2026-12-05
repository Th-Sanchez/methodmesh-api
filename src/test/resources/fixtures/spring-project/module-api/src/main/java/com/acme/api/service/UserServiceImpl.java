package com.acme.api.service;

import com.acme.core.dto.TokenResponse;
import com.acme.core.model.User;
import com.acme.core.repo.UserRepository;
import com.acme.core.service.NotificationSender;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final NotificationSender notificationSender;

    @Override
    public TokenResponse authenticate(String email) {
        User user = Optional.ofNullable(email)
                .flatMap(userRepository::findByEmail)
                .orElseThrow();

        String profileSummary = user.getProfile().describe();
        notificationSender.send(user.getEmail(), "Logged in: " + profileSummary);
        return new TokenResponse("jwt-" + email, profileSummary);
    }
}
