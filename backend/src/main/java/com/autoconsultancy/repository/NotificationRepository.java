package com.autoconsultancy.repository;

import com.autoconsultancy.entity.Notification;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface NotificationRepository extends MongoRepository<Notification, Long> {

    /** Paginated notifications for a user — does NOT load the full collection. */
    Page<Notification> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    /** DB-level count of unread notifications — avoids loading all records into memory. */
    long countByUserIdAndReadFalse(Long userId);

    /** Non-paginated list (kept for backwards compatibility — use sparingly). */
    List<Notification> findByUserId(Long userId);
}
