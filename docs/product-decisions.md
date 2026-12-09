# Product decisions

The senior-po agent (`.claude/agents/senior-po.md`) reads this log before every review and does not re-suggest a
declined item unless something material changed. Newest first. One line per suggestion the user decided on.

Format: `YYYY-MM-DD · PO-n · taken | declined | later · <title> — <reason or where it shipped>`

## Decisions

From the product review of the capital + max day loss change (dc58fa1 / 186cab4):

- 2026-12-09 · PO-10 · taken · Compare max day losses side by side on the portfolio page — feat/po-day-loss-followups
- 2026-12-09 · PO-9 · taken · Delete a stored report or backtest (with confirm) — feat/po-day-loss-followups
- 2026-12-09 · PO-8 · taken · Short capital / max day loss picker labels for phones — feat/po-day-loss-followups
- 2026-12-09 · PO-7 · taken · Name capital and max day loss in report trade links and PDFs — feat/po-day-loss-followups
- 2026-12-09 · PO-6 · taken · Fix the DayLossNote wording and link (Trading), no nag when 0 was chosen — feat/po-day-loss-followups
- 2026-12-09 · PO-5 · taken · Mark the combination matching the live limit '(live)' and open on it — feat/po-day-loss-followups
- 2026-12-09 · PO-4 · taken · Label portfolio-report backtests 'via portfolio report' instead of fake 'No limit' choices — feat/po-day-loss-followups
- 2026-12-09 · PO-3 · taken · Show max day loss on the strategy's backtest list, in Compare and on the backtest page — feat/po-day-loss-followups
- 2026-12-09 · PO-2 · taken · Label the run's field 'Max day loss for this run', not the live limit — feat/po-day-loss-followups
- 2026-12-09 · PO-1 · taken · Don't silently delete the previous backtest on re-run (keep runs made before a strategy edit) — feat/po-day-loss-followups

## Standing product calls (made before the agent existed)

- 2026-12-07 · — · declined · Extra weekday skips / trendSma 50 on Usha's strategies 498–505 — a 2-year test showed
  they cut profit; only revisit with a fresh 2-year out-of-sample check.
- 2026-12-08 · — · declined · Gap, trend, VIX and yesterday's-direction filters on the cup-and-handle strategies —
  they flipped between years.
- 2026-12-07 · — · declined · RVOL filter on Usha's strategies — index candles have no volume; it only cut winners.
- 2026-11-14 · — · declined · Live trading for users outside the live-access allowlist — Zerodha's static-IP rule
  (family only) and NSE algo-provider empanelment; everyone else stays on paper.
