package com.financeos.domain.instrument.price;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** NAVAll.txt with the Plan and Option columns (8 fields), and the older 6-field layout. */
class AmfiFeedEightColumnTest {

    private static final String HEADER8 =
            "Scheme Code;ISIN Div Payout/ ISIN Growth;ISIN Div Reinvestment;Scheme Name;Plan;Option;Net Asset Value;Date";
    private static final String EQUITY = "Open Ended Schemes(Equity Scheme - Large Cap Fund)";

    private static final String FEED8 = String.join("\n",
            HEADER8,
            " ",
            EQUITY,
            " ",
            "Example Mutual Fund",
            " ",
            "900001;INF000T01AA1;INF000T01AB9;Example Bluechip Fund;Regular Plan;IDCW-Re-investment;12.34;01-Dec-2026",
            "900002;INF000T01AC7;-;Example Bluechip Fund;Direct Plan;GROWTH;45.6789;01-Dec-2026",
            "900003;-;INF000T01AD5;Example Bluechip Fund;;;7.5;01-Dec-2026",
            "900004;INF000T01AE3;-;Example Broken Fund;Direct Plan;GROWTH;abc;01-Dec-2026",
            "900005;INF000T01AF0;-;Example Short Fund;Direct Plan",
            "900006;INF000T01AG8;-;Example NA Fund;Direct Plan;GROWTH;N.A.;01-Dec-2026");

    private AmfiFeedClient parse(String feed) {
        AmfiFeedClient client = new AmfiFeedClient(new PriceProperties());
        client.ingest(feed);
        return client;
    }

    @Test
    void parsesAllEightColumnLinesAndSkipsMalformedOnes() {
        AmfiFeedClient client = parse(FEED8);
        List<AmfiScheme> all = client.all();
        assertEquals(3, all.size());
        assertEquals(List.of("900001", "900002", "900003"), all.stream().map(AmfiScheme::schemeCode).toList());
    }

    @Test
    void headerAfterAByteOrderMarkStillMapsTheEightColumns() {
        List<AmfiScheme> all = parse("﻿" + FEED8.replace("\n", "\r\n")).all();
        assertEquals(3, all.size());
        assertEquals(new BigDecimal("12.34"), all.get(0).nav());
        assertEquals("Example Bluechip Fund - Regular Plan - IDCW-Re-investment", all.get(0).name());
    }

    @Test
    void nameJoinsSchemeNamePlanAndOption() {
        List<AmfiScheme> all = parse(FEED8).all();
        assertEquals("Example Bluechip Fund - Regular Plan - IDCW-Re-investment", all.get(0).name());
        assertEquals("Example Bluechip Fund - Direct Plan - GROWTH", all.get(1).name());
        assertEquals("Example Bluechip Fund", all.get(2).name());
    }

    @Test
    void navAndDateComeFromTheirNamedColumns() {
        AmfiScheme s = parse(FEED8).all().get(1);
        assertEquals(new BigDecimal("45.6789"), s.nav());
        assertEquals(LocalDate.of(2026, 12, 1), s.navDate());
    }

    @Test
    void bothIsinsAreIndexedForNavLookup() {
        AmfiFeedClient client = parse(FEED8);
        assertEquals(new BigDecimal("12.34"), client.getQuoteByIsin("INF000T01AA1").close());
        assertEquals(new BigDecimal("12.34"), client.getQuoteByIsin("INF000T01AB9").close());
        assertEquals(new BigDecimal("45.6789"), client.getQuoteBySchemeCode("900002").close());
    }

    @Test
    void dashIsinMeansNone() {
        AmfiFeedClient client = parse(FEED8);
        assertNull(client.getQuoteByIsin("-"));
        AmfiScheme growthOnly = client.all().get(1);
        assertEquals("INF000T01AC7", growthOnly.isin());
        assertNull(growthOnly.isinReinvest());
        AmfiScheme reinvestOnly = client.all().get(2);
        assertEquals("INF000T01AD5", reinvestOnly.isin());
        assertNull(reinvestOnly.isinReinvest());
        AmfiScheme both = client.all().get(0);
        assertEquals("INF000T01AA1", both.isin());
        assertEquals("INF000T01AB9", both.isinReinvest());
    }

    @Test
    void categoryStillAppliedToSchemeCodeAndBothIsins() {
        AmfiFeedClient client = parse(FEED8);
        assertEquals(EQUITY, client.getSchemeCategory("900001", null));
        assertEquals(EQUITY, client.getSchemeCategory(null, "INF000T01AB9"));
        assertEquals(EQUITY, client.all().get(1).category());
    }

    @Test
    void headerColumnOrderAndSpacingAreIgnored() {
        String feed = String.join("\n",
                "Scheme Code ; Scheme Name ; ISIN Growth ; ISIN  Div Reinvestment ; DATE ; Net Asset Value",
                "900010;Example Gilt Fund;INF000T01BA0;-;01-Dec-2026;9.99");
        AmfiFeedClient client = parse(feed);
        assertEquals(1, client.all().size());
        assertEquals("Example Gilt Fund", client.all().get(0).name());
        assertEquals(new BigDecimal("9.99"), client.getQuoteByIsin("INF000T01BA0").close());
    }

    @Test
    void oldSixColumnLayoutStillParsesWithPlainName() {
        String feed = String.join("\n",
                "Scheme Code;ISIN Div Payout/ ISIN Growth;ISIN Div Reinvestment;Scheme Name;Net Asset Value;Date",
                EQUITY,
                "900020;INF000T01CA8;INF000T01CB6;Example Old Fund - Direct Growth;3.21;01-Dec-2026");
        AmfiFeedClient client = parse(feed);
        assertEquals(1, client.all().size());
        assertEquals("Example Old Fund - Direct Growth", client.all().get(0).name());
        assertEquals(new BigDecimal("3.21"), client.getQuoteByIsin("INF000T01CB6").close());
    }

    @Test
    void noHeaderFallsBackToSixColumnPositions() {
        AmfiFeedClient client = parse("900030;INF000T01DA4;-;Example Headless Fund;1.50;01-Dec-2026");
        assertEquals(1, client.all().size());
        assertEquals(new BigDecimal("1.50"), client.getQuoteBySchemeCode("900030").close());
    }

    @Test
    void parseStatsCountDroppedLinesAndKeepFirst() {
        AmfiFeedClient.ParseStats stats = new AmfiFeedClient.ParseStats();
        AmfiFeedClient.parseAmfiFeed(FEED8, new java.util.ArrayList<>(), new java.util.HashMap<>(),
                new java.util.HashMap<>(), new java.util.HashMap<>(), new java.util.HashMap<>(), stats);
        assertEquals(2, stats.dropped);
        assertTrue(stats.firstBadLine.startsWith("900004"));
    }

    @Test
    void gaugeIsMinusOneBeforeLoadThenSchemeCount() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        AmfiFeedClient client = new AmfiFeedClient(new PriceProperties(), registry);
        assertEquals(-1.0, registry.get("financeos.price.amfi_schemes").gauge().value());
        client.ingest(FEED8);
        assertEquals(3.0, registry.get("financeos.price.amfi_schemes").gauge().value());
        client.ingest("Scheme Code;Something;Else\nrow;without;known;columns");
        assertEquals(0.0, registry.get("financeos.price.amfi_schemes").gauge().value());
    }
}
