package com.tradeanalysis.strategy.portfolio;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/portfolios")
@Tag(name = "Portfolios", description = "Groups of strategies and their combined, stored reports")
public class PortfolioController {

    public record PortfolioRequest(String name, String description, List<Long> strategyIds) {}

    public record TradingRequest(com.tradeanalysis.strategy.trading.TradingMode mode, String product) {}

    private final PortfolioService svc;
    private final com.tradeanalysis.strategy.trading.TradingService trading;

    public PortfolioController(PortfolioService svc, com.tradeanalysis.strategy.trading.TradingService trading) {
        this.svc = svc; this.trading = trading;
    }

    @PutMapping("/{id}/trading")
    @Operation(summary = "Switch every strategy of the portfolio to OFF, PAPER or LIVE for you (PAPER: Gold+; LIVE: Premium "
            + "with your own Kite account; both need your max day loss set). Strategies that can't trade are skipped")
    public com.tradeanalysis.strategy.trading.TradingService.BulkResult trading(@PathVariable Long id, @RequestBody TradingRequest body) {
        if (body == null || body.mode() == null)
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing required field: mode");
        return trading.setModes(svc.get(id).getStrategyIds(), body.mode(), body.product(), "portfolio " + id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a portfolio from existing strategies")
    public Portfolio create(@RequestBody PortfolioRequest body) {
        return svc.create(body.name(), body.description(), body.strategyIds());
    }

    @GetMapping
    @Operation(summary = "List portfolios")
    public List<Portfolio> list() { return svc.list(); }

    @GetMapping("/{id}")
    @Operation(summary = "Get a portfolio")
    public Portfolio get(@PathVariable Long id) { return svc.get(id); }

    @PutMapping("/{id}")
    @Operation(summary = "Edit a portfolio: name, description and/or strategyIds (omitted = unchanged). Changing the "
            + "strategies deletes all its stored reports (and the backtests they ran): run a fresh report afterwards")
    public PortfolioService.UpdateResult update(@PathVariable Long id, @RequestBody PortfolioRequest body) {
        if (body == null) throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Nothing to change");
        return svc.update(id, body.name(), body.description(), body.strategyIds());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete a portfolio with all its stored reports (and the backtests they ran); its strategies stay")
    public void delete(@PathVariable Long id) { svc.delete(id); }

    @PostMapping("/{id}/reports")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Backtest every strategy for each window and store the combined report per window")
    public List<PortfolioReport> run(@PathVariable Long id,
                                     @RequestParam(defaultValue = "30,90,180,360") List<Integer> windows,
                                     @RequestParam(defaultValue = "100000") double capital,
                                     @RequestParam(defaultValue = "") String symbol,
                                     @Parameter(description = "Max day loss for this report only (rupees, 0 = none); leave out for your account's")
                                     @RequestParam(required = false) Double maxDayLoss,
                                     @Parameter(description = "One side at a time for this report only; leave out for your account's setting")
                                     @RequestParam(required = false) Boolean oneSide,
                                     @Parameter(description = "One position per side for this report only; leave out for your account's setting")
                                     @RequestParam(required = false) Boolean onePerSide) {
        return svc.run(id, windows, capital, symbol, maxDayLoss, oneSide, onePerSide);
    }

    @DeleteMapping("/{id}/reports/{reportId}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete one stored report of the portfolio (and the backtests only it used)")
    public void deleteReport(@PathVariable Long id, @PathVariable Long reportId) { svc.deleteReport(id, reportId); }

    @GetMapping("/{id}/reports")
    @Operation(summary = "Stored reports of a portfolio, newest first")
    public List<PortfolioReport> reports(@PathVariable Long id) { return svc.reports(id); }
}
