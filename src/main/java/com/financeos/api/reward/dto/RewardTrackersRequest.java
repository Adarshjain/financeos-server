package com.financeos.api.reward.dto;

import org.springframework.lang.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Everything a dashboard board needs from the rewards engine in one call. Every list may be null or
 * empty; at most 50 items in total; duplicated ids are answered once.
 */
public record RewardTrackersRequest(
        @Nullable List<UUID> ruleIds,
        @Nullable List<UUID> milestoneIds,
        @Nullable List<UUID> capBucketIds,
        @Nullable List<RewardTotalQuery> totals) {
}
