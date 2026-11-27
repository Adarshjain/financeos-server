package com.financeos.domain.reward;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface RewardMilestoneRepository extends JpaRepository<RewardMilestone, UUID> {

    @Query("SELECT m FROM RewardMilestone m WHERE m.account.id = :accountId ORDER BY m.createdAt ASC")
    List<RewardMilestone> findByAccountIdOrderByCreatedAtAsc(@Param("accountId") UUID accountId);

    /** Milestones of several accounts, oldest first (batched totals). */
    @Query("SELECT m FROM RewardMilestone m WHERE m.account.id IN :accountIds ORDER BY m.createdAt ASC")
    List<RewardMilestone> findByAccountIdInOrderByCreatedAtAsc(@Param("accountIds") java.util.Collection<UUID> accountIds);

    /** Every milestone of one user across accounts: by account, then oldest first. */
    @Query("SELECT m FROM RewardMilestone m WHERE m.user.id = :userId ORDER BY m.account.id ASC, m.createdAt ASC")
    List<RewardMilestone> findByUserIdOrderByAccountIdAndCreatedAtAsc(@Param("userId") UUID userId);

    long countByCardholderId(UUID cardholderId);

    @Query("SELECT DISTINCT m.account.id FROM RewardMilestone m WHERE m.user.id = :userId")
    List<UUID> findDistinctAccountIdsByUserId(@Param("userId") UUID userId);

    /** One cheap existence check for the dashboard picker. */
    boolean existsByUser_Id(UUID userId);
}
