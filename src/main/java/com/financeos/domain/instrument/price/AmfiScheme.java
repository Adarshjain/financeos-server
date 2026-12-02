package com.financeos.domain.instrument.price;

import org.springframework.lang.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * One scheme line of the AMFI NAV feed. {@code category} is the scheme-category header the line
 * sits under, e.g. "Open Ended Schemes(Equity Scheme - Large Cap Fund)"; null when none preceded it.
 * {@code isin} is the payout/growth ISIN (or the reinvestment one when that is all the line has);
 * {@code isinReinvest} is the second ISIN when the line has both, else null.
 */
public record AmfiScheme(
        String schemeCode,
        String isin,
        String name,
        BigDecimal nav,
        LocalDate navDate,
        @Nullable String category,
        @Nullable String isinReinvest
) {
    public AmfiScheme(String schemeCode, String isin, String name, BigDecimal nav, LocalDate navDate,
                      @Nullable String category) {
        this(schemeCode, isin, name, nav, navDate, category, null);
    }

    public AmfiScheme(String schemeCode, String isin, String name, BigDecimal nav, LocalDate navDate) {
        this(schemeCode, isin, name, nav, navDate, null, null);
    }
}
