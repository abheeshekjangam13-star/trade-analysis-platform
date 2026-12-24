# Product decisions

The senior-po agent (`.claude/agents/senior-po.md`) reads this log before every review and does not re-suggest a
declined item unless something material changed. Newest first. One line per suggestion the user decided on.

Format: `YYYY-MM-DD · PO-n · taken | declined | later · <title> — <reason or where it shipped>`

## Decisions

From the product review of the EMA crossover gap filter (6fac64c / 7f82881, round 13; owner took all nine):

- 2026-12-13 · PO-1 · taken · Backtest page says why the gap filter skipped days in the words of the filter the run used (e.g. "their open was a gap-down of 0.2% or more, which this rule leaves out") — feat/ema-gap-ui
- 2026-12-13 · PO-2 · taken · Done stays usable while backtests re-run (they keep going after close); after a save the notice replaces the form — feat/ema-gap-ui
- 2026-12-13 · PO-3 · taken · Re-run names the plan for periods it could not run ("730 days needs Premium: see plans") — feat/ema-gap-ui
- 2026-12-13 · PO-4 · taken · Out-of-date reason shown as text under the run, not only on hover; gap tag tooltips name the strategy's size — feat/ema-gap-ui
- 2026-12-13 · PO-5 · taken · EMA rule sentence uses "On … days, buys …" / "Except on gap-down days …", no double colon — feat/ema-gap-ui
- 2026-12-13 · PO-6 · taken · Strategy list rule line wraps on phones (under 600px) instead of being cut — feat/ema-gap-ui
- 2026-12-13 · PO-7 · taken · Each backtest stores the EMA gap filter and size it ran with (V47); a Gap column on the strategy's runs — feat/ema-gap-filter + feat/ema-gap-ui
- 2026-12-13 · PO-8 · taken · Rule sentence says "the fast EMA crosses above the slow EMA" instead of "short average" — feat/ema-gap-ui
- 2026-12-13 · PO-9 · taken · Losing EMA backtests suggest a gap filter — feat/ema-gap-ui

From the PO dashboard review (phone + desktop, 2026-12-10; owner took all ten):

- 2026-12-10 · PO-D1 · taken · Paper trading really stops when a plan ends: new paper entries skipped by the runner and refused by the order service; exits still go out; strategies stay switched on and resume on renewal — fix/paper-after-plan-end
- 2026-12-10 · PO-1..2 · taken · Positions: Live and Paper boxes (P&L, "n trades · n won") whenever both are in use or a row's mode differs; Live/Paper tag on rows; max day loss is live's; phone rows become small cards — feat/dashboard-layout
- 2026-12-10 · PO-3 · taken · Readable option names "NIFTY 25850 PE · 15 Dec" (monthly "Dec monthly") on dashboard, Trading, Today and trades; exchange symbol on hover; PDF has no symbols — feat/dashboard-layout
- 2026-12-10 · PO-4, PO-10 · taken · Compare card: two-line rows with full name + ITM/ATM tag; "N on the old estimate · Re-run <period>", one backtest at a time, stops on a refusal, Retry for failures — feat/dashboard-layout
- 2026-12-10 · PO-5 · taken · Plan-ending banner on one line: what stops after the end date (live orders, paper trading, portfolios) with live/paper counts; details behind "What changes?" — feat/dashboard-layout
- 2026-12-10 · PO-6..9 · taken · Untraded strategies folded ("N haven't traded yet", heading "x of N traded"); Recent days Live/Paper columns; text status chips with live/paper counts; one day-loss bar (amber 50%, red 80%), limits as a line in the positions card — feat/dashboard-layout
- 2026-12-10 · — · taken · Layout: desktop left Positions → Strategies, right Compare → Recent days; phone Positions → Compare → Recent days → Strategies — feat/dashboard-layout

From the PO view on ranking strategies (owner idea, 2026-12-10):

- 2026-12-10 · PO-R7 · later · Server-side rank preference — localStorage for now
- 2026-12-10 · PO-R1..R6 · taken · No age cut on ranking (old estimate only; "as of" date, amber Re-run after 30 days); win-rate card shows ₹/trade; "loses overall" on any net loss; "(your lots)" labels on real results; visible help line on the dashboard card; consistency in step — feat/strike-choice
- 2026-12-10 · — · taken · Factual marks: "#n by <metric>" chip on ranked #1–#3 (positive, ≥3 ranked, own strategies only) + "Made money in N of N periods" badge; no medals, crowns or "best" — SEBI/advice risk
- 2026-12-10 · — · taken · Rank-by selector: Profit per trade (default), Total profit, Win rate; per lot; tie-breaks per trade → trades → name — owner asked for a profit vs win-rate choice
- 2026-12-10 · PO-7 · taken · Backtest vs real win rate per strategy, "differs" from 20 real trades and 15+ points — feat/strike-choice
- 2026-12-10 · PO-6 · taken · Real paper/live By-strategy table ranked separately, at actual lots — feat/strike-choice
- 2026-12-10 · PO-5 · taken · Dashboard "Compare your strategies" card (top 5, period + rank choice) — feat/strike-choice
- 2026-12-10 · PO-4 · taken · Ranking wording: own strategies only, "Rank by"/"Compare", disclaimer, no Best/Top/Recommended — feat/strike-choice
- 2026-12-10 · PO-3 · taken · Old-estimate runs not ranked, tagged with Re-run — feat/strike-choice
- 2026-12-10 · PO-2 · taken · Avg win / avg loss and ₹ per trade per window (grossWin/grossLoss/lots on strategy-performance) — feat/strike-choice
- 2026-12-10 · PO-1 · taken · Rank your strategies by period on the Strategies page (within live/paper/off), 20+ trades to rank — feat/strike-choice
- 2026-12-10 · — · declined · Win-rate-only ranking and a cross-user/platform strategy leaderboard — misleading for option buying; reads as advice; invites chasing last month's winner
- 2026-12-10 · — · noted · Per-lot figures spread charges across lots (slightly flattering with 2+ lots); zero-P&L trades count as losses — minor, accepted

From the product review of the ATM strike choice + option-model estimate (owner idea, 2026-12-10):

- 2026-12-10 · PO-11..14 · taken · Estimate cut-off at the real deploy time; old-estimate badges and notice; footing warnings in Compare portfolios — feat/strike-choice
- 2026-12-10 · PO-10 · taken · Compare two portfolios' reports side by side (window, capital and day loss matched; strategies paired by name) — feat/strike-choice
- 2026-12-10 · PO-9 · later · ATM paper clones of Usha's strategies in their own portfolio — after deploy, on staging; 4 weeks / 20+ paper trades before any live switch
- 2026-12-10 · PO-1..8 · taken · Strike setting ITM (default) / ATM on every engine; option-model estimate at each trade's strike (India VIX); wording in tables, PDFs and notes; ATM chip; confirm on strike change — feat/strike-choice
- 2026-12-10 · — · noted · Accepted approximations: day-loss stop crossing tolerance; in-minute closes still use 0.5; holiday expiries not moved back; candle stamp as entry time; signal text shows the old figure; parser ignores negation ("don't buy ATM")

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

- 2026-12-18 · senior-QA finding · taken (user chose) · The per-user strategy limit override applies always, even after the user's paid plan expires; the limit is set by an admin per user. Reason: the admin decides per account (used for BNT user, set to 100).

- 2026-12-18 · PO-1 · taken · Never suggest a plan with fewer strategies than the user has (an admin's lower limit no longer offers a cheaper plan) — rebuild/buy-levels
- 2026-12-18 · PO-2 · taken · Limit wording names the number, not the plan ("You've reached your limit of 100 strategies"); the plan is named only at the plan's own limit — rebuild/buy-levels
- 2026-12-18 · PO-3 · taken · Admin user list shows a custom strategy limit next to the plan — rebuild/buy-levels
- 2026-12-18 · PO-4 · taken · The user gets an email when an admin changes their strategy limit — rebuild/buy-levels

## Standing product calls (made before the agent existed)

- 2026-12-07 · — · declined · Extra weekday skips / trendSma 50 on Usha's strategies 498–505 — a 2-year test showed
  they cut profit; only revisit with a fresh 2-year out-of-sample check.
- 2026-12-08 · — · declined · Gap, trend, VIX and yesterday's-direction filters on the cup-and-handle strategies —
  they flipped between years.
- 2026-12-07 · — · declined · RVOL filter on Usha's strategies — index candles have no volume; it only cut winners.
- 2026-11-14 · — · declined · Live trading for users outside the live-access allowlist — Zerodha's static-IP rule
  (family only) and NSE algo-provider empanelment; everyone else stays on paper.

## 2026-12-22 · Armed-again push alert
- Alert fires when a not-armed buy level is armed again; once a day per user, strategy, side and level (DB guard, table rearm_alert_sent).
- Mode first in the title and body; live line names the gates (live trading on, live access, max day loss, kill switch) without claiming the alert checks them.
- Known gaps accepted: a level never seen NOT ARMED today (e.g. armed when the server first comes up) is not announced; the trade still runs on the close; no "no longer armed" follow-up yet. (A restart no longer loses a seen not-armed level: V51.)
- Phone hint only for Android (isAndroid); iOS push not verified, so no hint there.
- Rows in rearm_alert_sent are kept (one per user, strategy, side, level and day): small, not purged yet.
- The hint is hidden on the browser's push permission alone, not on the server subscription. A dropped subscription with permission still granted shows no hint: accepted for now.
- 2026-12-22 · armed-again alert, PO round 7 · taken: trigger and cutoff in the first push line; title "PE buy back on below 25,533" (the chart keeps the word "Armed"); shorter live line that keeps the live-trading gate; trimmed in-app not-armed sentence; before-window copy names the first candle that counts; last-candle window derived from each strategy's own cutoff.
- 2026-12-22 · restart memory of the armed-again alert: approved by the user and built (V51 rearm_not_armed). A restart reloads today's not-armed levels, so a re-arm after a restart is still announced.
- 2026-12-22 · deploy window: avoid deploys between 09:15 and 14:00 on trading days (a deploy restarts the server and the alert check). Taken as an ops note for the deploy notice.
- 2026-12-22 · later, not built: a second armed-again push for the same level on the same day (the card line "armed again at 11:20 (alert sent 10:05)" is the candidate); the "no longer armed" push.
- 2026-12-22 · PO round 8 (taken): first-line wording, "shows Armed again" in-app, chart direction, phone hint with cadence, "Last entry candle" wording. Pending the user: the push title verb ("buy back on" vs "buy if 5-min close").
- Not-armed memory rows: yesterday's rows are purged on the first check of each day.
- 2026-12-22 · candle label (armed-again alert, card, chart): keep the chart's start-time label (e.g. "the 09:15 candle"); PO's range form ("09:15–09:20") declined, so the push, card and chart name a candle the way its bar is labelled.
- 2026-12-22 · push title: the user chose "PAPER · NIFTY #499 PE armed again below 25,533" (replaces "buy back on", which reads as closing a short position). Live first line says "would try to buy", since an order can still be refused.
- 2026-12-22 · triggerOnReferenceClose (opt-in, default off): for previous-day and CPR strategies the 09:15 candle's close is the signal when it closes past the level; it buys at that close (09:20), exempt from entryFrom. Opening-range strategies reject the setting. Existing strategies and backtests are unchanged until switched on.
- 2026-12-22 · triggerOnReferenceClose, QA and PO fixes: 5-minute entry candles only; trigger needs the 09:15 candle inside entryUntil and the session; true/false validated in every mode; wording now says the buy is at 09:20 and ignores Entry from; editor checkbox for previous-day and CPR only. Open: status card still shows the baseline state (a trade shows as a trade; a refused trigger shows as not armed); no mid-session switch-on rule yet; no backtest or paper evidence yet.
