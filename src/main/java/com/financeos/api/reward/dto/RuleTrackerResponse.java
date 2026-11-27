package com.financeos.api.reward.dto;

import com.financeos.domain.reward.CapWindow;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One earning rule in its current window (first and last day inclusive): spend the rule counts (the reports'
 * Rule basis measure), what it
 * earned and, when capped, the cap. Only id and status are set when status is GONE; everything but
 * identity and dates is null when NOT_STARTED or ENDED. activeTo is the rule's last active day.
 * fallback is CALENDAR_MONTH or CALENDAR_YEAR when the window fell back to the calendar, else null.
 * unit is RUPEES or POINTS. earnedValueInr is null when the rule pays unvalued points.
 */
public record RuleTrackerResponse(
        UUID id,
        RewardTrackerStatus status,
        @Nullable UUID accountId,
        @Nullable String accountName,
        @Nullable String name,
        @Nullable LocalDate activeFrom,
        @Nullable LocalDate activeTo,
        @Nullable CapWindow windowType,
        @Nullable LocalDate windowStart,
        @Nullable LocalDate windowEnd,
        @Nullable String fallback,
        @Nullable Integer daysLeft,
        @Nullable BigDecimal spend,
        @Nullable BigDecimal earned,
        @Nullable String unit,
        @Nullable BigDecimal pointValueInr,
        @Nullable BigDecimal earnedValueInr,
        @Nullable RuleTrackerCap cap) {
}
