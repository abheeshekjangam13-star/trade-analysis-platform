package com.tradeanalysis.marketdata.client;

import com.tradeanalysis.marketdata.client.KiteInstrumentCache.FutContract;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class KiteInstrumentCacheTest {

    private static final String NFO = """
            instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange
            100,1,NIFTY26DECFUT,"NIFTY",0,2026-12-29,0,0.1,65,FUT,NFO-FUT,NFO
            101,2,NIFTY27JANFUT,"NIFTY",0,2027-01-26,0,0.1,65,FUT,NFO-FUT,NFO
            102,3,NIFTY27FEBFUT,"NIFTY",0,2027-02-23,0,0.1,65,FUT,NFO-FUT,NFO
            200,4,BANKNIFTY26DECFUT,"BANKNIFTY",0,2026-12-29,0,0.2,30,FUT,NFO-FUT,NFO
            300,5,FINNIFTY26DECFUT,"FINNIFTY",0,2026-12-29,0,0.1,60,FUT,NFO-FUT,NFO
            400,6,NIFTY26DEC25800CE,"NIFTY",0,2026-12-29,25800,0.05,65,CE,NFO-OPT,NFO
            500,7,RELIANCE26DECFUT,"RELIANCE",0,2026-12-29,0,0.1,500,FUT,NFO-FUT,NFO
            """;

    @Test
    void keepsOnlyTheFuturesOfTheAskedUnderlyings() throws Exception {
        Map<String, List<FutContract>> f = KiteInstrumentCache.parseFutures(NFO, Set.of("NIFTY", "BANKNIFTY"));
        assertThat(f).containsOnlyKeys("NIFTY", "BANKNIFTY");
        assertThat(f.get("NIFTY")).extracting(FutContract::tradingsymbol)
                .containsExactly("NIFTY26DECFUT", "NIFTY27JANFUT", "NIFTY27FEBFUT");
        assertThat(f.get("BANKNIFTY")).extracting(FutContract::token).containsExactly(200L);
    }

    @Test
    void frontMonthIsTheNearestExpiryOnOrAfterTheDay() throws Exception {
        List<FutContract> nifty = KiteInstrumentCache.parseFutures(NFO, Set.of("NIFTY")).get("NIFTY");
        assertThat(KiteInstrumentCache.frontMonth(nifty, LocalDate.parse("2026-12-07")).orElseThrow().token()).isEqualTo(100L);
        // expiry day still trades the expiring contract
        assertThat(KiteInstrumentCache.frontMonth(nifty, LocalDate.parse("2026-12-29")).orElseThrow().token()).isEqualTo(100L);
        // the day after, it rolls to January
        assertThat(KiteInstrumentCache.frontMonth(nifty, LocalDate.parse("2026-12-30")).orElseThrow().token()).isEqualTo(101L);
        assertThat(KiteInstrumentCache.frontMonth(nifty, LocalDate.parse("2027-03-01"))).isEmpty();
    }

    @Test
    void recognisesTheSyntheticFuturesSymbols() {
        assertThat(KiteInstrumentCache.isFuture("NIFTY FUT")).isTrue();
        assertThat(KiteInstrumentCache.isFuture("nifty fut")).isTrue();
        assertThat(KiteInstrumentCache.isFuture("BANKNIFTY FUT")).isTrue();
        assertThat(KiteInstrumentCache.isFuture("NIFTY 50")).isFalse();
        assertThat(KiteInstrumentCache.isFuture("NIFTY BANK")).isFalse();
    }
}
