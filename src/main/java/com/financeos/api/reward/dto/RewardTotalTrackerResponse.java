package com.financeos.api.reward.dto;

import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Rupee value of rewards earned from first to last day (both inclusive) of a period. valueInr is cash
 * plus valued points, the same figure the reward_earnings report's valueInr measure sums to. cards lists
 * only cards that earned something, biggest first. accountId is echoed; accountName is null for "all
 * cards". Only period, accountId and status are set when status is GONE.
 */
public record RewardTotalTrackerResponse(
        String period,
        @Nullable UUID accountId,
        @Nullable String accountName,
        RewardTrackerStatus status,
        @Nullable LocalDate from,
        @Nullable LocalDate to,
        @Nullable BigDecimal valueInr,
        @Nullable BigDecimal cashInr,
        List<RewardTotalCard> cards) {
}
