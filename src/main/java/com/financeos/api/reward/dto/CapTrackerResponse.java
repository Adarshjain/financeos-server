package com.financeos.api.reward.dto;

import com.financeos.domain.reward.CapWindow;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * One shared cap in its current window (first and last day inclusive). Only id and status are set when
 * status is GONE. unit is RUPEES or POINTS. ruleNames are the rules that feed the cap, sorted (may be
 * empty). A window with no usage still has one entry per counter with used 0.
 */
public record CapTrackerResponse(
        UUID id,
        RewardTrackerStatus status,
        @Nullable UUID accountId,
        @Nullable String accountName,
        @Nullable String name,
        @Nullable String unit,
        @Nullable BigDecimal cap,
        @Nullable CapWindow window,
        @Nullable LocalDate windowStart,
        @Nullable LocalDate windowEnd,
        @Nullable String fallback,
        @Nullable Integer daysLeft,
        @Nullable List<String> ruleNames,
        @Nullable List<TrackerCapUsage> usage) {
}
