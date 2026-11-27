package com.financeos.api.reward.dto;

import com.financeos.domain.reward.MilestoneBasis;
import com.financeos.domain.reward.MilestonePayoutType;
import com.financeos.domain.reward.MilestoneWindow;
import com.financeos.domain.reward.RewardType;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One milestone in its current window (first and last day inclusive). Only id and status are set when
 * status is GONE; everything but identity is null when NOT_STARTED or ENDED. fallback is CALENDAR_MONTH
 * or CALENDAR_YEAR when the window fell back to the calendar, else null. payoutValueInr is null when
 * the payout is unvalued points or has no value; payoutDate is null until it is achieved.
 */
public record MilestoneTrackerResponse(
        UUID id,
        RewardTrackerStatus status,
        @Nullable UUID accountId,
        @Nullable String accountName,
        @Nullable String name,
        @Nullable MilestoneWindow windowType,
        @Nullable LocalDate windowStart,
        @Nullable LocalDate windowEnd,
        @Nullable String fallback,
        @Nullable Integer daysLeft,
        @Nullable MilestoneBasis basis,
        @Nullable BigDecimal threshold,
        @Nullable BigDecimal progress,
        @Nullable BigDecimal remaining,
        @Nullable Boolean achieved,
        @Nullable MilestonePayoutType payoutType,
        @Nullable RewardType rewardType,
        @Nullable BigDecimal payoutValue,
        @Nullable BigDecimal payoutValueInr,
        @Nullable LocalDate payoutDate) {
}
