package com.dts.dts_learning_intelligence.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.UUID;

public final class JwtAccessVerifier {

    private final JwtParser parser;

    public JwtAccessVerifier(String accessSecret, String issuer) {
        if (accessSecret == null || accessSecret.isBlank()) {
            throw new IllegalArgumentException(
                    "JWT access secret must be configured"
            );
        }

        if (issuer == null || issuer.isBlank()) {
            throw new IllegalArgumentException(
                    "JWT issuer must be configured"
            );
        }

        this.parser = Jwts.parser()
                .verifyWith(Keys.hmacShaKeyFor(
                        decodeSecret(accessSecret)))
                .requireIssuer(issuer)
                .build();
    }

    public UUID verify(String token) {
        return verifiedSubject(parser.parseSignedClaims(token).getPayload());
    }

    public boolean hasPermissions(String token, UUID expectedSubject, java.util.Set<String> required) {
        Claims claims = parser.parseSignedClaims(token).getPayload();
        UUID subject=verifiedSubject(claims);
        Object permissions=claims.get("permissions");
        return subject.equals(expectedSubject) && permissions instanceof java.util.Collection<?> values
                && values.containsAll(required);
    }

    private static UUID verifiedSubject(Claims claims) {

        if (claims.getExpiration() == null
                || !claims.getExpiration().toInstant()
                .isAfter(Instant.now())) {
            throw new IllegalArgumentException(
                    "Invalid token expiration"
            );
        }

        if ("refresh".equals(claims.get("type"))) {
            throw new IllegalArgumentException(
                    "Refresh token is not allowed"
            );
        }

        String subject = claims.getSubject();

        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException(
                    "Token subject is required"
            );
        }

        UUID userId = UUID.fromString(subject);

        if (!userId.toString().equalsIgnoreCase(subject)) {
            throw new IllegalArgumentException(
                    "Invalid token subject"
            );
        }

        return userId;
    }

    // Compatible with the existing DTS Identity JwtProvider.
    private static byte[] decodeSecret(String secret) {
        byte[] bytes;

        try {
            bytes = Decoders.BASE64.decode(secret);
        } catch (Exception first) {
            try {
                bytes = Decoders.BASE64URL.decode(secret);
            } catch (Exception second) {
                bytes = secret.getBytes(StandardCharsets.UTF_8);
            }
        }

        if (bytes.length < 32) {
            try {
                bytes = MessageDigest.getInstance("SHA-256")
                        .digest(bytes);
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException(
                        "SHA-256 is unavailable", ex
                );
            }
        }

        return bytes;
    }
}
