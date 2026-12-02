package com.financeos.domain.instrument.price;

import com.financeos.domain.instrument.AssetClassifier;
import com.financeos.core.observability.ExtHttp;
import com.financeos.core.observability.Ops;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import com.financeos.core.observability.Events;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class AmfiFeedClient {

    private static final Logger log = LoggerFactory.getLogger(AmfiFeedClient.class);

    private static final DateTimeFormatter AMFI_DATE_FORMATTER = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("dd-MMM-yyyy")
            .toFormatter(Locale.ENGLISH);

    private final PriceProperties priceProperties;
    private final HttpClient httpClient;

    /** Schemes loaded at the last load; -1 until the first load, so an idle server never reads as 0. */
    private final AtomicInteger schemeCount = new AtomicInteger(-1);
    private volatile boolean loaded = false;
    private volatile List<AmfiScheme> cachedSchemes = List.of();
    private volatile Map<String, PriceQuote> navBySchemeCode = Map.of();
    private volatile Map<String, PriceQuote> navByIsin = Map.of();
    private volatile Map<String, String> categoryBySchemeCode = Map.of();
    private volatile Map<String, String> categoryByIsin = Map.of();

    public AmfiFeedClient(PriceProperties priceProperties) {
        this(priceProperties, null);
    }

    @Autowired
    public AmfiFeedClient(PriceProperties priceProperties, MeterRegistry registry) {
        if (registry != null) {
            Gauge.builder("financeos.price.amfi_schemes", schemeCount, AtomicInteger::get).register(registry);
        }
        this.priceProperties = priceProperties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                // AMFI now 302-redirects www.amfiindia.com -> portal.amfiindia.com for NAVAll.txt.
                // The JDK HttpClient default is Redirect.NEVER, so without this the feed download
                // gets the 302 (non-200) and silently returns empty — breaking MF search AND MF pricing.
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public void ensureLoaded() {
        if (!loaded) {
            synchronized (this) {
                if (!loaded) {
                    load();
                }
            }
        }
    }

    public synchronized void load() {
        PriceProperties.ProviderProperties props = priceProperties.getProviders().get("amfi");
        if (props != null && !props.isEnabled()) {
            log.info("AMFI price provider is disabled in configuration.");
            return;
        }

        String baseUrl = props != null && props.getBaseUrl() != null && !props.getBaseUrl().isBlank()
                ? props.getBaseUrl()
                : "https://www.amfiindia.com";
        String url = baseUrl.replaceAll("/+$", "") + "/spages/NAVAll.txt";
        long timeoutMs = props != null && props.getTimeoutMs() > 0 ? props.getTimeoutMs() : 30000L;

        try {
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .GET()
                    .build();

            HttpResponse<String> response = ExtHttp.send(Ops.PRICE_AMFI, httpClient, httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.error("Failed to fetch AMFI NAV file. HTTP status: {}", response.statusCode());
                return;
            }

            ingest(response.body());
            log.info("Loaded AMFI feed with {} schemes.", this.cachedSchemes.size());
        } catch (Exception e) {
            log.error("Error fetching AMFI NAV prices", e);
        }
    }

    /** Parses a NAVAll.txt body and swaps it in as the loaded feed. */
    synchronized void ingest(String body) {
        List<AmfiScheme> schemes = new ArrayList<>();
        Map<String, PriceQuote> bySchemeCode = new HashMap<>();
        Map<String, PriceQuote> byIsin = new HashMap<>();
        Map<String, String> catByCode = new HashMap<>();
        Map<String, String> catByIsin = new HashMap<>();
        ParseStats stats = new ParseStats();
        parseAmfiFeed(body, schemes, bySchemeCode, byIsin, catByCode, catByIsin, stats);
        if (stats.dropped > 0) {
            log.warn("AMFI feed: {} lines could not be parsed and were skipped; first: {}", stats.dropped,
                    stats.firstBadLine);
        }
        if (schemes.isEmpty() && body != null && !body.isBlank()) {
            String header = body.lines().map(l -> l.replace("﻿", "").trim()).filter(l -> l.startsWith("Scheme Code")).findFirst()
                    .orElse("(no header line)");
            log.error("AMFI feed yielded 0 schemes from a non-empty body; the feed layout may have changed. Header: {}",
                    header, StructuredArguments.keyValue("event", Events.PRICE_AMFI_EMPTY));
        }
        schemeCount.set(schemes.size());

        this.cachedSchemes = List.copyOf(schemes);
        this.navBySchemeCode = Map.copyOf(bySchemeCode);
        this.navByIsin = Map.copyOf(byIsin);
        this.categoryBySchemeCode = Map.copyOf(catByCode);
        this.categoryByIsin = Map.copyOf(catByIsin);
        this.loaded = true;
    }

    public List<AmfiScheme> all() {
        ensureLoaded();
        return cachedSchemes;
    }

    public PriceQuote getQuoteBySchemeCode(String schemeCode) {
        ensureLoaded();
        if (schemeCode == null || schemeCode.isBlank()) {
            return null;
        }
        return navBySchemeCode.get(schemeCode.trim());
    }

    public PriceQuote getQuoteByIsin(String isin) {
        ensureLoaded();
        if (isin == null || isin.isBlank()) {
            return null;
        }
        return navByIsin.get(isin.trim());
    }

    /**
     * The AMFI scheme-category header of a fund (by scheme code first, then ISIN), e.g.
     * "Open Ended Schemes(Equity Scheme - Large Cap Fund)"; null when the feed does not list it.
     */
    public String getSchemeCategory(String schemeCode, String isin) {
        ensureLoaded();
        if (schemeCode != null && !schemeCode.isBlank()) {
            String category = categoryBySchemeCode.get(schemeCode.trim());
            if (category != null) {
                return category;
            }
        }
        if (isin != null && !isin.isBlank()) {
            return categoryByIsin.get(isin.trim());
        }
        return null;
    }

    /**
     * Parses NAVAll.txt. Its layout is: the column-header line, then for each scheme category a
     * category header line ("Open Ended Schemes(Equity Scheme - Large Cap Fund)"), and under it, per
     * fund house, an AMC-name line ("HDFC Mutual Fund") followed by that house's ';'-separated scheme
     * lines, with blank lines in between. A category header applies to every scheme below it until
     * the next header; AMC-name lines (they name a "Mutual Fund") leave it in place. Any other line
     * without ';' is an unrecognised section header, so it clears the category: the schemes under it
     * get none rather than the previous section's. The category is indexed by scheme code and by both
     * ISINs; the first scheme listing a key wins.
     *
     * <p>Columns are read by the names in the header line, so the older 6-column layout (no Plan and
     * Option) and the current 8-column one both parse; with no header the old 6-column positions are
     * used. When Plan/Option columns exist the scheme name is "Scheme Name - Plan - Option" (non-blank
     * parts), since the variants of a fund differ only there. Lines that fail to parse are counted in
     * {@code stats}, not logged one by one.
     */
    static void parseAmfiFeed(String content, List<AmfiScheme> schemes, Map<String, PriceQuote> navBySchemeCode,
                              Map<String, PriceQuote> navByIsin, Map<String, String> categoryBySchemeCode,
                              Map<String, String> categoryByIsin) {
        parseAmfiFeed(content, schemes, navBySchemeCode, navByIsin, categoryBySchemeCode, categoryByIsin,
                new ParseStats());
    }

    /** Lines of a feed that looked like scheme lines but could not be parsed. */
    static final class ParseStats {
        int dropped;
        String firstBadLine;

        void drop(String line) {
            if (dropped++ == 0) {
                firstBadLine = line;
            }
        }
    }

    /** Column indexes of a scheme line; -1 for an absent optional column. */
    private record Columns(int code, int isinPayout, int isinReinvest, int name, int plan, int option, int nav,
                           int date) {
        static final Columns LEGACY = new Columns(0, 1, 2, 3, -1, -1, 4, 5);

        int minParts() {
            return Math.max(Math.max(Math.max(code, isinPayout), Math.max(isinReinvest, name)),
                    Math.max(nav, date)) + 1;
        }

        boolean hasPlanOrOption() {
            return plan >= 0 || option >= 0;
        }

        /** Maps header names to indexes; the legacy positions when a required column is missing. */
        static Columns fromHeader(String header) {
            Map<String, Integer> idx = new HashMap<>();
            String[] names = header.split(";", -1);
            int payout = -1;
            int reinvest = -1;
            for (int i = 0; i < names.length; i++) {
                String n = names[i].trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
                if (n.contains("isin div payout") || n.contains("isin growth")) {
                    payout = i;
                } else if (n.contains("isin div reinvestment")) {
                    reinvest = i;
                } else {
                    idx.putIfAbsent(n, i);
                }
            }
            int code = idx.getOrDefault("scheme code", -1);
            int name = idx.getOrDefault("scheme name", -1);
            int nav = idx.getOrDefault("net asset value", -1);
            int date = idx.getOrDefault("date", -1);
            if (code < 0 || name < 0 || nav < 0 || date < 0) {
                return LEGACY;
            }
            return new Columns(code, payout, reinvest, name, idx.getOrDefault("plan", -1),
                    idx.getOrDefault("option", -1), nav, date);
        }
    }

    private static String isinOrBlank(String raw) {
        String v = raw.trim();
        return "-".equals(v) ? "" : v;
    }

    private static String cell(String[] parts, int index) {
        return index >= 0 && index < parts.length ? parts[index].trim() : "";
    }

    /** An AMC-name line of NAVAll.txt, e.g. "Aditya Birla Sun Life Mutual Fund". */
    static boolean isAmcNameLine(String line) {
        return line.toLowerCase(java.util.Locale.ROOT).contains("mutual fund");
    }

    static void parseAmfiFeed(String content, List<AmfiScheme> schemes, Map<String, PriceQuote> navBySchemeCode,
                              Map<String, PriceQuote> navByIsin, Map<String, String> categoryBySchemeCode,
                              Map<String, String> categoryByIsin, ParseStats stats) {
        if (content == null || content.isBlank()) {
            return;
        }
        // trim() keeps a UTF-8 BOM, which would hide the header line and fall back to the 6-column positions.
        if (content.startsWith("﻿")) {
            content = content.substring(1);
        }

        Columns cols = Columns.LEGACY;
        String category = null;
        String[] lines = content.split("\r?\n");
        for (String line : lines) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("Scheme Code")) {
                cols = Columns.fromHeader(line);
                continue;
            }
            if (!line.contains(";")) {
                if (AssetClassifier.isCategoryHeader(line)) {
                    category = line;
                } else if (!isAmcNameLine(line)) {
                    category = null;
                }
                continue;
            }

            String[] parts = line.split(";", -1);
            if (parts.length < cols.minParts()) {
                stats.drop(line);
                continue;
            }

            String schemeCode = cell(parts, cols.code());
            // The feed writes "-" for a missing ISIN; treat it as none rather than indexing "-".
            String isinPayout = isinOrBlank(cell(parts, cols.isinPayout()));
            String isinReinvest = isinOrBlank(cell(parts, cols.isinReinvest()));
            String name = cell(parts, cols.name());
            if (cols.hasPlanOrOption()) {
                name = joinName(name, cell(parts, cols.plan()), cell(parts, cols.option()));
            }
            String navStr = cell(parts, cols.nav());
            String dateStr = cell(parts, cols.date());

            if (navStr.equalsIgnoreCase("N.A.") || navStr.isBlank()) {
                continue;
            }

            try {
                BigDecimal nav = new BigDecimal(navStr);
                LocalDate asOf = LocalDate.parse(dateStr, AMFI_DATE_FORMATTER);
                PriceQuote quote = new PriceQuote(nav, asOf);

                String primaryIsin = !isinPayout.isBlank() ? isinPayout : (!isinReinvest.isBlank() ? isinReinvest : null);
                schemes.add(new AmfiScheme(schemeCode, primaryIsin, name, nav, asOf, category,
                        !isinReinvest.isBlank() && !isinPayout.isBlank() ? isinReinvest : null));

                if (!schemeCode.isBlank()) {
                    navBySchemeCode.putIfAbsent(schemeCode, quote);
                }
                if (!isinPayout.isBlank()) {
                    navByIsin.putIfAbsent(isinPayout, quote);
                }
                if (!isinReinvest.isBlank()) {
                    navByIsin.putIfAbsent(isinReinvest, quote);
                }
                if (category != null) {
                    if (!schemeCode.isBlank()) {
                        categoryBySchemeCode.putIfAbsent(schemeCode, category);
                    }
                    if (!isinPayout.isBlank()) {
                        categoryByIsin.putIfAbsent(isinPayout, category);
                    }
                    if (!isinReinvest.isBlank()) {
                        categoryByIsin.putIfAbsent(isinReinvest, category);
                    }
                }
            } catch (Exception e) {
                stats.drop(line);
            }
        }
    }

    private static String joinName(String name, String plan, String option) {
        StringBuilder sb = new StringBuilder(name);
        for (String part : new String[] {plan, option}) {
            if (!part.isBlank()) {
                sb.append(sb.length() > 0 ? " - " : "").append(part);
            }
        }
        return sb.toString();
    }
}
