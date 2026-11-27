package com.financeos.domain.reward;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface RewardCapBucketRepository extends JpaRepository<RewardCapBucket, UUID> {

    @Query("SELECT b FROM RewardCapBucket b WHERE b.account.id = :accountId ORDER BY b.createdAt ASC")
    List<RewardCapBucket> findByAccountIdOrderByCreatedAtAsc(@Param("accountId") UUID accountId);

    /** Every bucket of one user across accounts: by account, then oldest first. */
    @Query("SELECT b FROM RewardCapBucket b WHERE b.user.id = :userId ORDER BY b.account.id ASC, b.createdAt ASC")
    List<RewardCapBucket> findByUserIdOrderByAccountIdAndCreatedAtAsc(@Param("userId") UUID userId);

    /** Buckets of several accounts, oldest first (the inbox reads every card at once). */
    @Query("SELECT b FROM RewardCapBucket b WHERE b.account.id IN :accountIds ORDER BY b.createdAt ASC")
    List<RewardCapBucket> findByAccountIdInOrderByCreatedAtAsc(@Param("accountIds") java.util.Collection<UUID> accountIds);

    /** One cheap existence check for the dashboard picker. */
    boolean existsByUser_Id(UUID userId);
}
