package com.financeos.domain.reward;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RewardRuleRepository extends JpaRepository<RewardRule, UUID> {

    @EntityGraph(attributePaths = {"categories"})
    Optional<RewardRule> findWithCategoriesById(UUID id);

    /**
     * All rules of an account, highest priority first (evaluation order). Categories and the shared cap
     * bucket come in the same query (the bucket is a to-one join, so it adds no rows; the categories
     * collection fetch is de-duplicated by Hibernate 6, which returns each root entity once).
     */
    @EntityGraph(attributePaths = {"categories", "capBucket"})
    @Query("SELECT r FROM RewardRule r WHERE r.account.id = :accountId ORDER BY r.priority DESC, r.createdAt ASC")
    List<RewardRule> findByAccountIdOrderByPriorityDesc(@Param("accountId") UUID accountId);

    /** Rules of several accounts, in evaluation order per account; categories and cap buckets fetched in the same query. */
    @EntityGraph(attributePaths = {"categories", "capBucket"})
    @Query("SELECT r FROM RewardRule r WHERE r.account.id IN :accountIds ORDER BY r.priority DESC, r.createdAt ASC")
    List<RewardRule> findByAccountIdInOrderByPriorityDesc(@Param("accountIds") java.util.Collection<UUID> accountIds);

    /** Every rule of one user across accounts: by account, then evaluation order; same graph as the per-account read. */
    @EntityGraph(attributePaths = {"categories", "capBucket"})
    @Query("SELECT r FROM RewardRule r WHERE r.user.id = :userId ORDER BY r.account.id ASC, r.priority DESC, r.createdAt ASC")
    List<RewardRule> findByUserIdOrderByAccountIdAndPriorityDesc(@Param("userId") UUID userId);

    long countByCapBucketId(UUID capBucketId);

    /** Rule counts for several cap buckets as (bucketId, count) rows; buckets without rules are absent. */
    @Query("SELECT r.capBucket.id, COUNT(r) FROM RewardRule r WHERE r.capBucket.id IN :bucketIds GROUP BY r.capBucket.id")
    List<Object[]> countGroupedByCapBucketId(@Param("bucketIds") java.util.Collection<UUID> bucketIds);

    long countByAccountId(UUID accountId);

    /** Rule counts for several accounts as (accountId, count) rows; accounts without rules are absent (one query, not one per account). */
    @Query("SELECT r.account.id, COUNT(r) FROM RewardRule r WHERE r.account.id IN :accountIds GROUP BY r.account.id")
    List<Object[]> countGroupedByAccountId(@Param("accountIds") java.util.Collection<UUID> accountIds);

    long countByCardholderId(UUID cardholderId);

    @Query("SELECT DISTINCT r.account.id FROM RewardRule r WHERE r.user.id = :userId")
    List<UUID> findDistinctAccountIdsByUserId(@Param("userId") UUID userId);

    /** One cheap existence check for the dashboard picker. */
    boolean existsByUser_Id(UUID userId);
}
