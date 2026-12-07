package com.tradeanalysis.strategy.engine;

import com.tradeanalysis.common.dto.Candle;
import com.tradeanalysis.common.dto.Interval;
import com.tradeanalysis.common.dto.PriceSeries;
import com.tradeanalysis.common.indicator.Params;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Index candles carry no volume (Kite gives 0 for an index), so minRvol (see {@link EntryGuard}) reads the index
 * future's: this copies the 5-min futures volume (NIFTY FUT, BANKNIFTY FUT) onto the index's 5-min candles with the
 * same start. Prices are untouched. Only when the strategy sets minRvol; when the futures candles can't be had the
 * series is returned as it was and the rule doesn't apply.
 */
public final class FuturesVolume {

    private static final Logger log = LoggerFactory.getLogger(FuturesVolume.class);

    private FuturesVolume() {}

    public static PriceSeries attach(MarketDataClient md, PriceSeries five, Params params) {
        if (!EntryGuard.rvolOn(params) || five == null || five.candles().isEmpty()) return five;
        String symbol = NiftyOpeningBreakoutEngine.underlyingOf(params).futuresSymbol;
        Instant from = five.candles().get(0).timestamp();
        Instant to = five.candles().get(five.candles().size() - 1).timestamp().plus(Duration.ofMinutes(5));
        Map<Instant, Long> vol = new HashMap<>();
        try {
            for (Candle c : CandleMemo.getRange(md, symbol, Interval.MINUTE_5, from, to).candles())
                if (c.volume() > 0) vol.put(c.timestamp(), c.volume());
        } catch (RuntimeException e) {
            log.warn("RVOL {} 5-min candles not available for {}..{}: {}; minRvol not applied", symbol, from, to, e.getMessage());
            return five;
        }
        if (vol.isEmpty()) return five;
        List<Candle> out = new ArrayList<>(five.candles().size());
        for (Candle c : five.candles()) {
            Long v = vol.get(c.timestamp());
            out.add(v == null ? c : new Candle(c.timestamp(), c.open(), c.high(), c.low(), c.close(), v));
        }
        return new PriceSeries(five.symbol(), five.interval(), out);
    }
}
