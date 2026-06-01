package com.vidstream.api.service;

import com.vidstream.api.dto.AuthRequest;
import com.vidstream.api.dto.AuthResponse;
import com.vidstream.api.model.User;
import com.vidstream.api.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Service
public class UserService implements UserDetailsService {

    private final UserRepository            users;
    private final PasswordEncoder           passwordEncoder;
    private final JwtService                jwt;
    private final AuthenticationConfiguration authConfig;  // framework-managed — breaks circular dep

    public UserService(UserRepository users, PasswordEncoder passwordEncoder,
                       JwtService jwt, AuthenticationConfiguration authConfig) {
        this.users           = users;
        this.passwordEncoder = passwordEncoder;
        this.jwt             = jwt;
        this.authConfig      = authConfig;
    }

    public AuthResponse register(AuthRequest request) {
        if (users.findByUsername(request.username()).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Username already taken");
        }
        User user = new User();
        user.setUsername(request.username());
        user.setPassword(passwordEncoder.encode(request.password()));  // BCrypt hash
        users.save(user);
        log.info("Registered user: {}", request.username());
        return new AuthResponse(jwt.generateToken(user.getUsername()));
    }

    public AuthResponse login(AuthRequest request) {
        try {
            authConfig.getAuthenticationManager().authenticate(
                    new UsernamePasswordAuthenticationToken(request.username(), request.password()));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }
        User user = users.findByUsername(request.username()).orElseThrow();
        return new AuthResponse(jwt.generateToken(user.getUsername()));
    }

    // Spring Security calls this when it needs to load a user by username (e.g. during JWT validation)
    @Override
    public User loadUserByUsername(String username) throws UsernameNotFoundException {
        return users.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));
    }
}
