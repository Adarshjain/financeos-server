package com.financeos.api.reward.dto;

import org.springframework.lang.Nullable;

import java.util.UUID;

/**
 * One rewards total to compute. period is this_month, previous_month, current_fy, prev_fy or
 * last_12_months; accountId null means every card with earning rules.
 */
public record RewardTotalQuery(String period, @Nullable UUID accountId) {
}
