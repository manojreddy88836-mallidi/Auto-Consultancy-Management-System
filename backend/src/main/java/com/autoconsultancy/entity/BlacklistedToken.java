package com.autoconsultancy.entity;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * Persisted JWT blacklist entry.
 *
 * <p>When a user logs out (or a token is explicitly revoked), the token is stored
 * here with its natural expiry. MongoDB automatically deletes the document once
 * {@code expiresAt} is in the past (via a TTL index on the field).
 *
 * <p>Unlike the previous in-memory {@link com.autoconsultancy.security.TokenBlacklist},
 * this survives JVM restarts and Render redeploys.
 */
@Document(collection = "blacklisted_tokens")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BlacklistedToken {

    /** The raw JWT string (or its SHA-256 hash for very long tokens). */
    @Id
    private String token;

    /**
     * Exact instant this token expires naturally.
     * MongoDB TTL index deletes the document automatically after this time.
     */
    @Indexed(expireAfterSeconds = 0)
    private Instant expiresAt;
}
