package com.financeos.domain.reward;

import com.financeos.domain.reward.RewardCalculationService.ReportLine;
import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The per-line figures the {@code reward_earnings} report datasource and the rewards trackers both
 * read, defined once so a tile and a report agree to the paisa.
 */
public final class RewardLineValues {

    private static final String UNIT_RUPEES = "RUPEES";
    private static final String UNIT_POINTS = "POINTS";

    private RewardLineValues() {
    }

    /**
     * The datasource's {@code amount} measure of one line: the transaction amount, carried only by the
     * transaction's first line so that sums never count a transaction twice.
     */
    public static BigDecimal amount(ReportLine reportLine) {
        BigDecimal amount = reportLine.line().amount();
        return reportLine.primary() && amount != null ? amount : BigDecimal.ZERO;
    }

    /** Rupee value of an amount in a reward unit, 2 places; unvalued points are worth zero. */
    public static BigDecimal valueInr(@Nullable BigDecimal amount, @Nullable String unit, @Nullable BigDecimal pointValueInr) {
        if (amount == null) {
            return zero();
        }
        if (UNIT_RUPEES.equals(unit)) {
            return amount.setScale(2, RoundingMode.HALF_UP);
        }
        if (UNIT_POINTS.equals(unit) && pointValueInr != null) {
            return amount.multiply(pointValueInr).setScale(2, RoundingMode.HALF_UP);
        }
        return zero();
    }

    private static BigDecimal zero() {
        return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }
}
