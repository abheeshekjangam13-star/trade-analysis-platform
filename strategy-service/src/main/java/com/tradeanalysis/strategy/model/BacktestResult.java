package com.tradeanalysis.strategy.model;

import com.tradeanalysis.common.dto.Signal;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "backtest_result")
public class BacktestResult {

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.EAGER)
    private Strategy strategy;

    private String symbol;
    private Instant fromDate;
    private Instant toDate;
    private double initialCapital;
    private double finalCapital;
    private double totalReturn;   // percentage
    private double maxDrawdown;   // percentage
    private int    totalTrades;
    private int    winningTrades;
    private double sharpeRatio;

    private Integer lookbackDays;
    private int skippedTrades;              // trades left out: the capital free at their entry could not buy a lot
    private Double maxDayLoss;              // the user's max day loss the run applied (null = none, see DayLossStop)
    private int dayLossStops;               // days on which it was reached
    private Long runByUserId;               // user who ran the backtest (null before users existed)
    private String gapFilter;               // EMA crossover only: the gap filter the run used (NONE = none); null before V47 or for other engines
    private Double gapPct;                  // the gap size in percent the run used with that filter
    private Instant createdAt = Instant.now();

    @Transient
    private List<Signal> signals;  // not persisted – returned in the response

    protected BacktestResult() {}

    public BacktestResult(Strategy strategy, String symbol,
                          Instant fromDate, Instant toDate,
                          double initialCapital, double finalCapital,
                          double totalReturn, double maxDrawdown,
                          int totalTrades, int winningTrades,
                          double sharpeRatio, List<Signal> signals) {
        this.strategy = strategy; this.symbol = symbol;
        this.fromDate = fromDate; this.toDate = toDate;
        this.initialCapital = initialCapital; this.finalCapital = finalCapital;
        this.totalReturn = totalReturn; this.maxDrawdown = maxDrawdown;
        this.totalTrades = totalTrades; this.winningTrades = winningTrades;
        this.sharpeRatio = sharpeRatio; this.signals = signals;
    }

    public Long getId() { return id; }
    public Strategy getStrategy() { return strategy; }
    public String getSymbol() { return symbol; }
    public Instant getFromDate() { return fromDate; }
    public Instant getToDate() { return toDate; }
    public double getInitialCapital() { return initialCapital; }
    public double getFinalCapital() { return finalCapital; }
    public double getTotalReturn() { return totalReturn; }
    public double getMaxDrawdown() { return maxDrawdown; }
    public int getTotalTrades() { return totalTrades; }
    public int getWinningTrades() { return winningTrades; }
    public double getSharpeRatio() { return sharpeRatio; }
    public Integer getLookbackDays() { return lookbackDays; }
    public int getSkippedTrades() { return skippedTrades; }
    public void setSkippedTrades(int skippedTrades) { this.skippedTrades = skippedTrades; }
    public Double getMaxDayLoss() { return maxDayLoss; }
    public int getDayLossStops() { return dayLossStops; }

    @Transient private Boolean fromReport;   // a portfolio report ran it (see StrategyService.getBacktests); not stored
    public Boolean getFromReport() { return fromReport; }
    public void setFromReport(Boolean fromReport) { this.fromReport = fromReport; }
    @Transient private Double reportMaxDayLoss;   // the max day loss the newest report using it applied (0 = none); not stored
    public Double getReportMaxDayLoss() { return reportMaxDayLoss; }
    public void setReportMaxDayLoss(Double v) { this.reportMaxDayLoss = v; }
    public void setDayLoss(Double maxDayLoss, int stops) { this.maxDayLoss = maxDayLoss; this.dayLossStops = stops; }
    public Long getRunByUserId() { return runByUserId; }
    public Instant getCreatedAt() { return createdAt; }
    public String getGapFilter() { return gapFilter; }
    public Double getGapPct() { return gapPct; }
    public void setGapSetting(String gapFilter, Double gapPct) { this.gapFilter = gapFilter; this.gapPct = gapPct; }

    public void setRunContext(int lookbackDays, Long runByUserId) {
        this.lookbackDays = lookbackDays; this.runByUserId = runByUserId;
    }
    public List<Signal> getSignals() { return signals; }
}
