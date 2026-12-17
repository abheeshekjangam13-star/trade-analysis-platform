package com.tradeanalysis.strategy.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;

@Entity
@Table(name = "nifty_trade_log")
public class NiftyTradeLog {

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long backtestResultId;
    private Long strategyId;
    private String symbol;

    private LocalDate tradeDate;
    private int tradeNumber;        // 1 or 2 within the day

    private String breakoutType;    // BULLISH / BEARISH
    private double referenceHigh;
    private double referenceLow;
    private Instant referenceTimestamp;

    private Instant entryTimestamp;
    private double entrySpotPrice;
    private String optionType;      // CE / PE
    private int strikePrice;
    private int lots;               // lots taken (after the capital limit, see CapitalFit)
    private int requestedLots;      // lots the strategy asked for, before any capital limit
    private int lotSize;

    private Double initialStopLoss; // reference-candle midpoint (nullable: rows predate this column)
    private Double finalStopLoss;   // trailing SL in force at exit

    private Double gapPercent;      // 09:15 open vs previous session close (nullable: rows predate this column)
    private Double charges;         // brokerage + statutory costs deducted from estimatedPnl

    private Instant exitTimestamp;
    private double exitSpotPrice;
    private String exitReason;      // SL_HIT / TARGET_HIT / EOD_SQUAREOFF
    private String skipReason;      // null = taken; CAPITAL = a portfolio report left it out (no capital free at entry)

    // P&L minus charges and the slippage allowance: (exitPremium − entryPremium) × lotSize × lots when the trade has
    // real option prices (see OptionPrices), else the estimated premium move at the trade's strike (see estimatedMove) × lotSize × lots
    private double estimatedPnl;

    // Real option prices (null = estimated): the contract live trading would have bought, its premium when the entry
    // was taken (the signal candle's close) and when the exit was (the end of the exit minute)
    private String optionSymbol;
    private Double entryPremium;
    private Double exitPremium;
    // Slippage allowance in option points per side (bought this much above the market, sold this much below), taken
    // off the P&L; null = none. Set by OptionPrices.
    private Double slippage;

    /** The contract's 1-minute closes by minute start, while a backtest prices the trade (not stored, not sent). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient java.util.NavigableMap<Instant, Double> premiumCloses;

    private Instant createdAt = Instant.now();

    protected NiftyTradeLog() {}

    public NiftyTradeLog(Long strategyId, String symbol, LocalDate tradeDate, int tradeNumber,
                         String breakoutType, double referenceHigh, double referenceLow,
                         Instant referenceTimestamp, Instant entryTimestamp, double entrySpotPrice,
                         String optionType, int strikePrice, int lots, int lotSize, double initialStopLoss) {
        this.strategyId = strategyId;
        this.symbol = symbol;
        this.tradeDate = tradeDate;
        this.tradeNumber = tradeNumber;
        this.breakoutType = breakoutType;
        this.referenceHigh = referenceHigh;
        this.referenceLow = referenceLow;
        this.referenceTimestamp = referenceTimestamp;
        this.entryTimestamp = entryTimestamp;
        this.entrySpotPrice = entrySpotPrice;
        this.optionType = optionType;
        this.strikePrice = strikePrice;
        this.lots = lots;
        this.requestedLots = lots;
        this.lotSize = lotSize;
        this.initialStopLoss = initialStopLoss;
        this.finalStopLoss = initialStopLoss;
    }

    public void close(Instant exitTimestamp, double exitSpotPrice, String exitReason, double finalStopLoss) {
        this.finalStopLoss = finalStopLoss;
        this.exitTimestamp = exitTimestamp;
        this.exitSpotPrice = exitSpotPrice;
        this.exitReason = exitReason;
        if (premiumCloses != null) this.exitPremium = premiumAt(exitPricedAt());
        this.estimatedPnl = pnlFor(lots);
    }

    /**
     * Closes the trade inside a minute at index price {@code exitSpot}: the backtests' max day loss checked tick by tick,
     * as live trading does, reached the limit there. With real prices the option's exit is its price at the minute's
     * start moved by half the index move (ATM delta), as no tick prices are kept; {@code spotAtStart} is the index then.
     */
    public void closeInMinute(Instant at, Instant minuteStart, double spotAtStart, double exitSpot, String reason, double finalStopLoss) {
        this.finalStopLoss = finalStopLoss;
        this.exitTimestamp = at;
        this.exitSpotPrice = exitSpot;
        this.exitReason = reason;
        if (premiumCloses != null && entryPremium != null) {
            Double p0 = premiumAt(minuteStart);
            if (p0 == null) p0 = entryPremium;
            double move = optionType.equals("CE") ? exitSpot - spotAtStart : spotAtStart - exitSpot;
            this.exitPremium = Math.max(0.05, p0 + 0.5 * move);
        }
        this.estimatedPnl = pnlFor(lots);
    }

    /**
     * Prices the trade with its option's real 1-minute candles: the entry premium at {@code enteredAt} (when the signal
     * candle closed and live trading would buy) and, once closed, the exit premium. Without a premium at the entry the
     * trade stays estimated.
     */
    public void priceWith(String optionSymbol, java.util.NavigableMap<Instant, Double> closes, Instant enteredAt) {
        Double entry = premiumBefore(closes, enteredAt);
        if (entry == null) return;
        this.optionSymbol = optionSymbol;
        this.premiumCloses = closes;
        this.entryPremium = entry;
        this.exitPremium = exitTimestamp == null ? null : premiumAt(exitPricedAt());
        if (exitTimestamp != null) this.estimatedPnl = pnlFor(lots);
    }

    /**
     * When the exit is priced. An engine stamps an exit with the 1-minute candle the stop or target was hit in and live
     * trading sells as that minute ends; the max day loss closes trades at the moment it is checked (a minute's end).
     */
    private Instant exitPricedAt() {
        return "MAX_DAY_LOSS".equals(exitReason) ? exitTimestamp : exitTimestamp.plusSeconds(60);
    }

    /** The option's price at {@code at}: the close of the latest minute ending by then (null without real prices). */
    public Double premiumAt(Instant at) {
        return premiumCloses == null ? null : premiumBefore(premiumCloses, at);
    }

    /** The close of the latest minute that ended by {@code at}, if it ended at most 5 minutes before; null if none. */
    static Double premiumBefore(java.util.NavigableMap<Instant, Double> closes, Instant at) {
        if (closes == null || at == null) return null;
        java.util.Map.Entry<Instant, Double> e = closes.lowerEntry(at.minusSeconds(59));
        return e == null || e.getKey().isBefore(at.minusSeconds(6 * 60)) ? null : e.getValue();
    }

    /**
     * Sets the slippage allowance (option points per side) and restates the P&L of a closed trade with it: the premiums
     * stay the market's prices, the P&L pays the allowance on both the entry and the exit.
     */
    public void useSlippage(double pointsPerSide) {
        this.slippage = pointsPerSide;
        if (exitTimestamp != null) this.estimatedPnl = pnlFor(lots);
    }

    /** The slippage allowance for {@code n} lots, both sides together, in rupees. */
    private double slippageCost(int n) {
        return slippage == null ? 0 : 2 * slippage * lotSize * n;
    }

    /** True when the P&L comes from the option's real prices, not the estimate. */
    public boolean hasRealPrices() { return entryPremium != null && exitPremium != null; }

    /**
     * Sets the lots this trade is taken with, for backtests that must fit their capital (see CapitalFit), and
     * restates its estimated P&L for them. Only for a closed trade.
     */
    public void resize(int newLots) {
        int oldLots = this.lots;
        this.lots = newLots;
        if (exitTimestamp != null) this.estimatedPnl = pnlFor(newLots);
        // The capital shown for the trade follows its lots (estimated() ran before the resize).
        if (estEntryPremium != null && oldLots > 0) {
            this.capitalUsed = (double) Math.round(estEntryPremium * newLots * lotSize);
            if (capitalUsedPct != null) this.capitalUsedPct = Math.round(capitalUsedPct * newLots / oldLots * 10) / 10.0;
        }
    }

    /**
     * What the trade would make if the index were at this price with no time passed since the entry: the estimate's
     * option price for that index move (charges included). Used for the index-move part of a P&L inside a minute.
     */
    public double pnlAt(double spot) {
        return estimatedMove(spot, entryInstant()) * lotSize * lots - (charges == null ? 0 : charges) - slippageCost(lots);
    }

    /**
     * What the trade would make if it closed at {@code at}: at the option's real price then when the trade has real
     * prices, else the estimate at this index price (charges included either way).
     */
    public double pnlAt(Instant at, double spot) {
        Double premium = entryPremium == null ? null : premiumAt(at);
        if (premium == null) return estimatedMove(spot, at) * lotSize * lots - (charges == null ? 0 : charges) - slippageCost(lots);
        return (premium - entryPremium) * lotSize * lots - (charges == null ? 0 : charges) - slippageCost(lots);
    }

    /**
     * P&L for a number of lots, minus charges: the real premium move × lot size × lots when the trade has real prices,
     * else the estimated premium move (see {@link #estimatedMove}) × lot size × lots.
     */
    private double pnlFor(int n) {
        if (hasRealPrices()) return (exitPremium - entryPremium) * lotSize * n - (charges == null ? 0 : charges) - slippageCost(n);
        return estimatedMove(exitSpotPrice, exitTimestamp) * lotSize * n - (charges == null ? 0 : charges) - slippageCost(n);
    }

    // Price the estimate with the option model at the trade's strike (see estimatedMove); off = half the index move.
    // Backtests and portfolio reports turn it on for every trade (OptionPrices.apply); not stored.
    @Transient private boolean optionModel;
    @Transient private Double modelVolatility;   // the day's India VIX (× the index factor); null = 14%

    /** {@link #useOptionModel(Double)} at the usual 14% volatility. */
    public void useOptionModel() { useOptionModel(null); }

    /**
     * Prices this trade's estimate with the option model at its strike from now on, at {@code volatility} (the day's
     * India VIX as a fraction, already × the index factor; null = 14%), restating a closed trade's P&L.
     */
    public void useOptionModel(Double volatility) {
        this.optionModel = true;
        this.modelVolatility = volatility != null && volatility > 0 ? volatility : null;
        if (exitTimestamp != null) this.estimatedPnl = pnlFor(lots);
    }

    /** Volatility when the day's India VIX isn't known: its usual level, 14% (Bank Nifty uses the same factor of 1.0 as NIFTY). */
    static double estimateVolatility(com.tradeanalysis.common.market.Underlying u) {
        return com.tradeanalysis.strategy.estimate.OptionEstimates.DEFAULT_IV
                * com.tradeanalysis.strategy.estimate.OptionEstimates.volatilityFactor(u);
    }

    /** When the trade was entered (older rows without an entry time: 09:20 on its day). */
    private Instant entryInstant() {
        return entryTimestamp != null ? entryTimestamp : tradeDate.atTime(9, 20).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant();
    }

    /**
     * The option's estimated premium change per unit from the entry to the index at {@code spot} at {@code at}:
     * Black-Scholes at the trade's own strike and expiry, before and after, so the strike counts (an option in the
     * money moves more with the index than an ATM one, and loses less to time) and so does the time held. Until
     * {@link #useOptionModel} (and for rows without a strike): the old estimate, half the index move.
     */
    double estimatedMove(double spot, Instant at) {
        boolean call = "CE".equals(optionType);
        if (!optionModel || tradeDate == null || strikePrice <= 0 || entrySpotPrice <= 0 || spot <= 0) return (call ? spot - entrySpotPrice : entrySpotPrice - spot) * 0.5;
        com.tradeanalysis.common.market.Underlying u = com.tradeanalysis.common.market.Underlying.of(symbol);
        LocalDate expiry = com.tradeanalysis.strategy.estimate.OptionEstimates.expiryFor(u, tradeDate);
        double vol = modelVolatility != null ? modelVolatility : estimateVolatility(u);
        Instant start = entryInstant(), end = at == null || at.isBefore(start) ? start : at;
        double in = com.tradeanalysis.strategy.estimate.OptionEstimates.price(call, entrySpotPrice, strikePrice,
                com.tradeanalysis.strategy.estimate.OptionEstimates.yearsToExpiry(start, expiry), vol);
        double out = com.tradeanalysis.strategy.estimate.OptionEstimates.price(call, spot, strikePrice,
                com.tradeanalysis.strategy.estimate.OptionEstimates.yearsToExpiry(end, expiry), vol);
        return out - in;
    }

    /** Live use: record the stop currently in force on a still-open trade. */
    public void trackStop(double currentStop) { this.finalStopLoss = currentStop; }

    /** Call before {@link #close}: gap at the open and the round-trip charges for this trade. */
    public void setContext(Double gapPercent, double charges) {
        this.gapPercent = gapPercent;
        this.charges = charges;
    }

    public void setBacktestResultId(Long id) { this.backtestResultId = id; }

    public Long getId()                   { return id; }
    public Long getBacktestResultId()     { return backtestResultId; }
    public Long getStrategyId()           { return strategyId; }
    public String getSymbol()             { return symbol; }
    public LocalDate getTradeDate()       { return tradeDate; }
    public int getTradeNumber()           { return tradeNumber; }
    public String getBreakoutType()       { return breakoutType; }
    public double getReferenceHigh()      { return referenceHigh; }
    public double getReferenceLow()       { return referenceLow; }
    public Instant getReferenceTimestamp(){ return referenceTimestamp; }
    public Instant getEntryTimestamp()    { return entryTimestamp; }
    public double getEntrySpotPrice()     { return entrySpotPrice; }
    public String getOptionType()         { return optionType; }
    public int getStrikePrice()           { return strikePrice; }
    public int getLots()                  { return lots; }
    public int getLotSize()               { return lotSize; }
    public Double getGapPercent()         { return gapPercent; }
    public Double getCharges()            { return charges; }
    public Double getInitialStopLoss()    { return initialStopLoss; }
    public Double getFinalStopLoss()      { return finalStopLoss; }
    public Instant getExitTimestamp()     { return exitTimestamp; }
    public double getExitSpotPrice()      { return exitSpotPrice; }
    public String getExitReason()         { return exitReason; }
    public double getEstimatedPnl()       { return estimatedPnl; }
    public String getOptionSymbol()       { return optionSymbol; }
    public Double getEntryPremium()       { return entryPremium; }
    public Double getExitPremium()        { return exitPremium; }
    public Double getSlippage()           { return slippage; }
    public Instant getCreatedAt()         { return createdAt; }

    // ── Estimates for display (not stored; see OptionEstimates) ──────────────
    @Transient private Double estEntryPremium;   // option premium per unit at entry (the real one when known, else Black-Scholes, India VIX)
    @Transient private Double capitalUsed;       // estEntryPremium × lots × lotSize
    @Transient private Double capitalUsedPct;    // of the backtest's capital
    @Transient private Double estIv;             // volatility used (India VIX / 100)
    @Transient private Boolean ivAssumed;        // true when India VIX wasn't available
    @Transient private Double backtestCapital;   // capital the trade's backtest ran with (lots were sized to it)
    @Transient private Double backtestMaxDayLoss;   // max day loss the trade's backtest applied (null = none)
    @Transient private Boolean backtestFromReport;  // the trade's backtest was run by a portfolio report

    public void estimated(double premium, Double capital, double iv, boolean assumed) {
        this.estEntryPremium = Math.round(premium * 100) / 100.0;
        this.capitalUsed = (double) Math.round(premium * lots * lotSize);
        this.capitalUsedPct = capital == null || capital <= 0 ? null : Math.round(capitalUsed / capital * 1000) / 10.0;
        this.estIv = Math.round(iv * 1000) / 1000.0;
        this.ivAssumed = assumed;
    }

    public int getRequestedLots()         { return requestedLots; }
    public Double getEstEntryPremium()    { return estEntryPremium; }
    public Double getCapitalUsed()        { return capitalUsed; }
    public Double getCapitalUsedPct()     { return capitalUsedPct; }
    public Double getEstIv()              { return estIv; }
    public Boolean getIvAssumed()         { return ivAssumed; }
    public Double getBacktestCapital()    { return backtestCapital; }
    public Double getBacktestMaxDayLoss() { return backtestMaxDayLoss; }
    public Boolean getBacktestFromReport() { return backtestFromReport; }
    public String getSkipReason()         { return skipReason; }
    /** Marks the trade as left out (e.g. CAPITAL: not even one lot was free at its entry); its P&L is what it would have made. */
    public void markSkipped(String reason) { this.skipReason = reason; }
    public void setBacktestCapital(Double capital) { this.backtestCapital = capital; }
    public void setBacktestMaxDayLoss(Double limit) { this.backtestMaxDayLoss = limit; }
    public void setBacktestFromReport(Boolean fromReport) { this.backtestFromReport = fromReport; }

    /**
     * This trade as a portfolio report counted it (see PortfolioTrades): the lots the shared capital bought, the P&L at
     * those lots, whether it was left out, and the exit (the max day loss may have closed it early). Only the copy in
     * hand changes: never saved back over the backtest's own trade.
     */
    public void asCountedByPortfolio(int lots, double pnl, String skipReason, Instant exitTimestamp, double exitSpotPrice,
                                     String exitReason, String optionSymbol, Double entryPremium, Double exitPremium, Double slippage) {
        this.lots = lots; this.estimatedPnl = pnl; this.skipReason = skipReason;
        this.exitTimestamp = exitTimestamp; this.exitSpotPrice = exitSpotPrice; this.exitReason = exitReason;
        this.optionSymbol = optionSymbol; this.entryPremium = entryPremium; this.exitPremium = exitPremium; this.slippage = slippage;
    }
}
