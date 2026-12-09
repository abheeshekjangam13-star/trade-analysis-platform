# Product decisions

The senior-po agent (`.claude/agents/senior-po.md`) reads this log before every review and does not re-suggest a
declined item unless something material changed. Newest first. One line per suggestion the user decided on.

Format: `YYYY-MM-DD · PO-n · taken | declined | later · <title> — <reason or where it shipped>`

## Decisions

## Standing product calls (made before the agent existed)

- 2026-12-07 · — · declined · Extra weekday skips / trendSma 50 on Usha's strategies 498–505 — a 2-year test showed
  they cut profit; only revisit with a fresh 2-year out-of-sample check.
- 2026-12-08 · — · declined · Gap, trend, VIX and yesterday's-direction filters on the cup-and-handle strategies —
  they flipped between years.
- 2026-12-07 · — · declined · RVOL filter on Usha's strategies — index candles have no volume; it only cut winners.
- 2026-11-14 · — · declined · Live trading for users outside the live-access allowlist — Zerodha's static-IP rule
  (family only) and NSE algo-provider empanelment; everyone else stays on paper.
