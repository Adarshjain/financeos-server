package com.financeos.api.reward.dto;

import com.financeos.domain.reward.CapWindow;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The cap on a rule (its own, or the shared one it belongs to) in its current window; first and last
 * day are both inclusive. fallback is CALENDAR_MONTH or CALENDAR_YEAR when the window had to fall back
 * to the calendar, else null. sharedRuleCount is how many rules feed the cap (1 for the rule's own cap).
 */
public record RuleTrackerCap(
        BigDecimal cap,
        String unit,
        CapWindow window,
        LocalDate windowStart,
        LocalDate windowEnd,
        @Nullable String fallback,
        @Nullable UUID bucketId,
        @Nullable String bucketName,
        int sharedRuleCount,
        List<TrackerCapUsage> usage) {
}
