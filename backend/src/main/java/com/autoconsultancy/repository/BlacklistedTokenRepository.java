package com.autoconsultancy.repository;

import com.autoconsultancy.entity.BlacklistedToken;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

/**
 * Repository for persisted JWT blacklist entries.
 *
 * <p>MongoDB automatically evicts expired entries via a TTL index on
 * {@code BlacklistedToken.expiresAt} (see {@code MongoIndexConfig}).
 */
@Repository
public interface BlacklistedTokenRepository extends MongoRepository<BlacklistedToken, String> {

    /** Returns true if the token has been explicitly revoked and not yet expired. */
    boolean existsById(String token);
}
