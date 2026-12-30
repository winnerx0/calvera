package com.winnerx0.calvera.reviews.internal;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface PrReviewRepository extends JpaRepository<PrReview, Long> {

    @Query(value = """
            SELECT r.* FROM pr_reviews r JOIN projects p ON p.id = r.project_id
            WHERE r.id = :id AND p.user_id = :userId
            """, nativeQuery = true)
    Optional<PrReview> findByIdAndOwner(Long id, Long userId);

    @Query(value = """
            SELECT r.* FROM pr_reviews r JOIN projects p ON p.id = r.project_id
            WHERE p.user_id = :userId
            ORDER BY r.created_at DESC, r.id DESC
            """, nativeQuery = true)
    List<PrReview> findAllForOwner(Long userId);

    @Query(value = """
            SELECT r.* FROM pr_reviews r JOIN projects p ON p.id = r.project_id
            WHERE p.user_id = :userId AND r.project_id = :projectId
            ORDER BY r.created_at DESC, r.id DESC
            """, nativeQuery = true)
    List<PrReview> findByProjectIdAndOwner(Long projectId, Long userId);

    @Query(value = """
            SELECT * FROM pr_reviews
            WHERE (publication_status = 'PENDING' AND status IN ('PENDING', 'ANALYZING', 'DONE')
                OR publication_status = 'PUBLISHING' AND status = 'DONE')
                AND (lease_until IS NULL OR lease_until <= :now)
            ORDER BY id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<PrReview> lockNextAvailable(Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from PrReview r where r.id = :id and r.claimToken = :claimToken and r.leaseUntil > :now")
    Optional<PrReview> lockActiveClaim(Long id, UUID claimToken, Instant now);

    @Modifying
    @Query("""
            update PrReview r set r.leaseUntil = :leaseUntil
            where r.id = :id and r.claimToken = :claimToken and r.leaseUntil > :now
            """)
    int renewClaim(Long id, UUID claimToken, Instant now, Instant leaseUntil);
}
