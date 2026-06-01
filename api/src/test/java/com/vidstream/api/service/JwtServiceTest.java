package com.vidstream.api.service;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure unit tests — no Spring context, no Docker. JwtService is instantiated directly.
 * These guard the security-critical signing/verification logic.
 */
class JwtServiceTest {

    // 64 chars = 512 bits, satisfies HMAC-SHA key length requirements
    private static final String SECRET =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final JwtService jwt = new JwtService(SECRET, 24);

    private UserDetails user(String name) {
        return User.withUsername(name).password("x").authorities(List.of()).build();
    }

    @Test
    void generatesTokenAndExtractsUsername() {
        String token = jwt.generateToken("pranit");
        assertEquals("pranit", jwt.extractUsername(token));
    }

    @Test
    void validTokenPassesValidation() {
        String token = jwt.generateToken("pranit");
        assertTrue(jwt.isValid(token, user("pranit")));
    }

    @Test
    void tokenForOneUserIsNotValidForAnother() {
        String token = jwt.generateToken("pranit");
        assertFalse(jwt.isValid(token, user("attacker")));
    }

    @Test
    void tamperedTokenIsRejected() {
        String token = jwt.generateToken("pranit");
        String tampered = token.substring(0, token.length() - 3) + "xyz";
        assertFalse(jwt.isValid(tampered, user("pranit")));
    }

    @Test
    void tokenSignedWithDifferentSecretIsRejected() {
        JwtService other = new JwtService(
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff", 24);
        String foreignToken = other.generateToken("pranit");
        assertFalse(jwt.isValid(foreignToken, user("pranit")));
    }

    @Test
    void expiredTokenIsRejected() {
        // expiry of 0 hours → token expires immediately
        JwtService instant = new JwtService(SECRET, 0);
        String token = instant.generateToken("pranit");
        assertFalse(instant.isValid(token, user("pranit")));
    }

    @Test
    void garbageTokenIsRejectedNotThrown() {
        // isValid must swallow parse errors and return false (the filter relies on this)
        assertFalse(jwt.isValid("not.a.jwt", user("pranit")));
    }
}
