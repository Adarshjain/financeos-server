package com.financeos.api.reward.dto;

import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * One card's earnings in a total's period. Points are this card's own and are never added to another
 * card's. pointsValueInr is null when the card has no point value; its points then add nothing to valueInr.
 */
public record RewardTotalCard(
        UUID accountId,
        String accountName,
        BigDecimal cashInr,
        BigDecimal points,
        @Nullable BigDecimal pointValueInr,
        @Nullable BigDecimal pointsValueInr,
        BigDecimal valueInr) {
}
