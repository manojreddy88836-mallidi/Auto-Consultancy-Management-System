package com.autoconsultancy.security;

import com.autoconsultancy.entity.BlacklistedToken;
import com.autoconsultancy.repository.BlacklistedTokenRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Date;

/**
 * Persistent JWT token blacklist backed by MongoDB.
 *
 * <p>Tokens are stored in the {@code blacklisted_tokens} collection with a TTL
 * index on {@code expiresAt}. MongoDB automatically evicts expired entries, so no
 * manual purge is needed. Unlike the previous in-memory implementation, this
 * survives JVM restarts and Render redeploys — logged-out tokens cannot be reused
 * after a service restart.
 *
 * <p>Thread-safe: all operations delegate to the Spring Data repository which uses
 * the thread-safe MongoDB driver connection pool.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TokenBlacklist {

    private final BlacklistedTokenRepository repository;

    /**
     * Adds {@code token} to the persistent blacklist.
     *
     * @param token  the raw JWT string
     * @param expiry the token's natural expiry time (used as TTL deadline)
     */
    public void blacklist(String token, Date expiry) {
        BlacklistedToken entry = BlacklistedToken.builder()
                .token(token)
                .expiresAt(expiry.toInstant())
                .build();
        repository.save(entry);
        log.debug("[TokenBlacklist] Token blacklisted, expires at {}", expiry.toInstant());
    }

    /**
     * Returns {@code true} if the token has been explicitly revoked.
     * Expired entries are automatically absent (removed by MongoDB TTL).
     */
    public boolean isBlacklisted(String token) {
        return repository.existsById(token);
    }
}
