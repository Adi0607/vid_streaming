package com.vidstream.api.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

// Separate from SecurityConfig so PasswordEncoder has no dependencies of its own.
// Moving it into SecurityConfig created a circular chain:
//   SecurityConfig → JwtAuthFilter → UserService → PasswordEncoder → SecurityConfig
@Configuration
public class PasswordConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
