package com.financeos.domain.instrument.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.financeos.api.instrument.dto.InstrumentCandidate;
import com.financeos.domain.instrument.InstrumentType;
import com.financeos.domain.instrument.price.AmfiFeedClient;
import com.financeos.domain.instrument.price.AmfiScheme;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AmfiInstrumentSearchProviderTest {

    private AmfiInstrumentSearchProvider provider;

    @BeforeEach
    void setUp() {
        AmfiFeedClient feed = mock(AmfiFeedClient.class);
        LocalDate d = LocalDate.of(2026, 12, 1);
        when(feed.all()).thenReturn(List.of(
                new AmfiScheme("900001", "INF000T01AA1", "Example Bluechip Fund - Regular Plan - IDCW-Re-investment",
                        new BigDecimal("12.34"), d, null, "INF000T01AB9"),
                new AmfiScheme("900002", "INF000T01AC7", "Example Bluechip Fund - Direct Plan - GROWTH",
                        new BigDecimal("45.67"), d)));
        provider = new AmfiInstrumentSearchProvider(feed);
    }

    @Test
    void payoutIsinQueryReturnsSchemeWithThatIsin() {
        List<InstrumentCandidate> out = provider.search("INF000T01AA1", InstrumentType.mutual_fund);
        assertEquals(1, out.size());
        assertEquals("INF000T01AA1", out.get(0).isin());
        assertEquals("900001", out.get(0).amfiCode());
    }

    @Test
    void reinvestIsinQueryReturnsSchemeWithThatIsin() {
        List<InstrumentCandidate> out = provider.search("inf000t01ab9", InstrumentType.mutual_fund);
        assertEquals(1, out.size());
        assertEquals("INF000T01AB9", out.get(0).isin());
        assertEquals("900001", out.get(0).amfiCode());
    }

    @Test
    void nameSearchMatchesPlanAndOptionAndKeepsPrimaryIsin() {
        List<InstrumentCandidate> out = provider.search("direct plan - growth", InstrumentType.mutual_fund);
        assertEquals(1, out.size());
        assertEquals("INF000T01AC7", out.get(0).isin());
        assertTrue(out.get(0).name().endsWith("GROWTH"));
        assertEquals(2, provider.search("bluechip", null).size());
    }
}
