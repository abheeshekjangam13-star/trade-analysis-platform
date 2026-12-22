package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.notify.PushService;
import com.tradeanalysis.strategy.notify.PushService.Alert;
import com.tradeanalysis.strategy.trading.StrategyStatusService.State;
import com.tradeanalysis.strategy.trading.StrategyStatusService.Status;
import com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "Armed again" push alert. A buy level was NOT ARMED (its last 5-min candle was already past it, so the engine needs a
 * close back inside first), and now it is inside again: a close through it would buy. Sent at most once a day per user,
 * strategy, side and level (the guard is in the database, so a restart cannot repeat it), on trading days, to users with
 * push alerts on.
 *
 * Known limits, by design: a level is announced only after this check (or a restart's reload of today's memory) has seen
 * it NOT ARMED. A level never seen NOT ARMED today, e.g. one that is armed when the server first comes up, is not
 * announced: a missed alert, never a false one. The guard is written before the push is sent, and a push that fails to
 * send is not retried that day. A re-arm after the day's trade is done is not announced, as the status page shows the
 * strategy as done. The alert does not know whether live trading is switched on right now: the live line says what an
 * order needs, and the order path refuses it when those are not met.
 */
@Component
public class RearmAlerts {

    private static final Logger log = LoggerFactory.getLogger(RearmAlerts.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int TTL_SECONDS = 3600;

    private final PushService push;
    private final StrategyStatusService statuses;
    private final TradingDays days;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    /** Keys seen NOT_ARMED today (kept in the database too, so a restart reloads them). An INSIDE after one is the re-arm to announce. */
    private final Set<String> notArmed = ConcurrentHashMap.newKeySet();
    private volatile LocalDate day;

    public RearmAlerts(PushService push, StrategyStatusService statuses, TradingDays days, JdbcTemplate jdbc, Clock clock) {
        this.push = push; this.statuses = statuses; this.days = days; this.jdbc = jdbc; this.clock = clock;
    }

    /** Every minute from 09:00 to 14:59 on weekdays; outside the entry window no strategy reports a waiting level. */
    @Scheduled(cron = "${push.alerts.rearm-cron:0 * 9-14 * * MON-FRI}", zone = "Asia/Kolkata")
    public void check() {
        check(clock.instant());
    }

    /** One check at {@code now}: trading days only, users with push on, each user's failure kept to that user. */
    void check(Instant now) {
        LocalDate today = now.atZone(IST).toLocalDate();
        if (!days.coversYear(today.getYear()))
            log.warn("REARM no NSE holidays listed for {}: add this year's dates to trading.market-holidays", today.getYear());
        if (!days.isTradingDay(today)) return;
        if (!today.equals(day)) { notArmed.clear(); notArmed.addAll(loadNotArmed(today)); day = today; }
        if (!push.enabled()) return;
        for (Long u : push.subscribedUsers()) {
            try {
                for (Alert a : alerts(u, statuses.forUser(u), now)) {
                    try { push.notify(u, a); }   // claimed already: one failed send must not drop the rest
                    catch (RuntimeException e) { log.warn("REARM push to user {} failed: {}", u, e.getMessage()); }
                }
            } catch (RuntimeException e) {
                log.warn("REARM check for user {} skipped: {}", u, e.getMessage());
            }
        }
    }

    /** The alerts due now for one user's statuses; records the not-armed levels for the next check. */
    List<Alert> alerts(Long userId, List<Status> list, Instant now) {
        LocalDate today = now.atZone(IST).toLocalDate();
        List<Alert> out = new ArrayList<>();
        for (Status s : list) {
            if (s.state() != State.WAITING || s.triggers() == null) continue;
            for (Trigger t : s.triggers()) {
                String key = userId + "|" + s.strategyId() + "|" + t.side() + "|" + Math.round(t.level());
                if (Trigger.NOT_ARMED.equals(t.state())) {
                    if (!notArmed.contains(key)) {   // record it durably first; memory only once the row is in
                        try { markNotArmed(key, today); notArmed.add(key); }
                        catch (RuntimeException e) { log.warn("REARM memory for {} not saved, retried next check: {}", key, e.getMessage()); }
                    }
                    continue;
                }
                // BEFORE_WINDOW sits between NOT_ARMED and INSIDE when the window opens late: it keeps the flag.
                if (!Trigger.INSIDE.equals(t.state())) continue;
                if (!notArmed.contains(key)) continue;   // armed all along, or first seen armed: not news
                // Claim first. A database error keeps this level's flag, so the next check retries it; the other levels
                // in this check still go out. The flag clears on a successful claim, and when the day's alert was sent.
                try {
                    Alert due = armedAgain(s, t, now);   // built before the claim: a failure here leaves the claim unused
                    if (claim(key + "|" + today, today)) out.add(due);
                } catch (RuntimeException e) {
                    log.warn("REARM claim for {} failed, retried next check: {}", key, e.getMessage());
                    continue;
                }
                notArmed.remove(key);   // announced (or already sent today): no longer news
                try { forgetNotArmed(key, today); }
                catch (RuntimeException e) { log.warn("REARM memory for {} not cleared (the alert is already sent): {}", key, e.getMessage()); }
            }
        }
        return out;
    }

    /** Today's not-armed levels from the database: what a restart reloads, so it doesn't forget a level seen not armed. */
    Set<String> loadNotArmed(LocalDate today) {
        if (jdbc == null) return Set.of();
        jdbc.update("DELETE FROM rearm_not_armed WHERE not_armed_day < ?", today);   // yesterday's memory is done: purge it
        return new java.util.HashSet<>(jdbc.queryForList("SELECT not_armed_key FROM rearm_not_armed WHERE not_armed_day = ?", String.class, today));
    }

    void markNotArmed(String key, LocalDate today) {
        if (jdbc == null) return;
        jdbc.update("INSERT INTO rearm_not_armed (not_armed_key, not_armed_day) VALUES (?, ?) ON CONFLICT DO NOTHING", key, today);
    }

    void forgetNotArmed(String key, LocalDate today) {
        if (jdbc == null) return;
        jdbc.update("DELETE FROM rearm_not_armed WHERE not_armed_key = ? AND not_armed_day = ?", key, today);
    }

    /** Records the alert as sent for the day; false when it already was (today, even before a restart). */
    boolean claim(String key, LocalDate today) {
        if (jdbc == null) return true;   // no database (tests): nothing to dedupe against
        return jdbc.update("INSERT INTO rearm_alert_sent (alert_key, sent_day) VALUES (?, ?) ON CONFLICT DO NOTHING", key, today) == 1;
    }

    static Alert armedAgain(Status s, Trigger t, Instant now) {
        String lvl = String.format(Locale.ENGLISH, "%,d", Math.round(t.level()));
        String index = s.underlying() == null ? "The index" : s.underlying();
        String indexShort = index.replace(" 50", "");   // NIFTY 50 -> NIFTY; NIFTY BANK stays
        String past = "CE".equals(t.side()) ? "above" : "below";
        boolean live = s.mode() == TradingMode.LIVE;
        LocalTime nowIst = now.atZone(IST).toLocalTime();
        boolean lastCandle = s.entryUntil() != null && !nowIst.isBefore(s.entryUntil().minusMinutes(5));
        // Trigger and cutoff first: a collapsed lock-screen card shows only the first lines.
        String cutoff = s.entryUntil() == null ? "" : lastCandle
                ? " Last entry candle: " + s.entryUntil().minusMinutes(5) + "–" + s.entryUntil()
                    + ". No new entries after " + s.entryUntil() + "."
                : " No new entries after " + s.entryUntil() + ".";
        StringBuilder body = new StringBuilder()
                .append("A 5-min close ").append(past).append(' ').append(lvl).append(live ? " would try to buy " : " buys ").append(t.side()).append('.').append(cutoff);
        body.append('\n').append(live
                ? "Live order only if live trading, live access, max day loss and kill switch allow it."
                : "No real order (paper).");
        if (t.baselineAt() != null) body.append("\nBased on the ").append(t.baselineAt()).append(" candle, as of ")
                .append(nowIst.withSecond(0).withNano(0)).append('.');
        return new Alert((live ? "LIVE" : "PAPER") + " · " + indexShort + " #" + s.strategyId() + " " + t.side() + " armed again " + past + " " + lvl,
                body.toString(), "/trading", "rearm-" + s.strategyId() + "-" + t.side() + "-" + lvl + "-" + now.atZone(IST).toLocalDate(),
                TTL_SECONDS);
    }
}
