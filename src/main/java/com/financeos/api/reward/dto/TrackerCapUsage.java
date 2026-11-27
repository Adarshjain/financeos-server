package com.financeos.api.reward.dto;

import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Cap used in the current window: one entry for an account-wide cap (no cardholder), one per
 * cardholder for a per-cardholder cap. remaining is never negative. spendToMax is the extra eligible
 * spend that reaches the cap (0 when none is left), null when it cannot be worked out.
 */
public record TrackerCapUsage(
        @Nullable UUID cardholderId,
        @Nullable String cardholderLabel,
        BigDecimal used,
        BigDecimal remaining,
        @Nullable BigDecimal spendToMax) {
}
