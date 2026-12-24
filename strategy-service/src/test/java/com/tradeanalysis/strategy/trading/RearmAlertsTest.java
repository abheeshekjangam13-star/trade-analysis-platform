package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.notify.PushService;
import com.tradeanalysis.strategy.notify.PushService.Alert;
import com.tradeanalysis.strategy.trading.StrategyStatusService.State;
import com.tradeanalysis.strategy.trading.StrategyStatusService.Status;
import com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.BEFORE_WINDOW;
import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.INSIDE;
import static com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger.NOT_ARMED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RearmAlertsTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Instant TUE_1030 = ZonedDateTime.of(2026, 12, 22, 10, 30, 0, 0, IST).toInstant();
    private static final Instant TUE_1356 = ZonedDateTime.of(2026, 12, 22, 13, 56, 0, 0, IST).toInstant();
    private static final Instant WED_1030 = ZonedDateTime.of(2026, 12, 23, 10, 30, 0, 0, IST).toInstant();

    private final Set<String> claimed = new HashSet<>();

    /** The real alert logic, with the database guard replaced by a set. */
    private RearmAlerts alerts(PushService push, StrategyStatusService statuses, TradingDays days) {
        return new RearmAlerts(push, statuses, days, null, Clock.systemUTC()) {
            @Override boolean claim(String key, LocalDate today) { return claimed.add(key); }
        };
    }

    private static Trigger pe(String state) {
        return new Trigger("PE", 25533, -29, 25600.0, null, state, "09:15", 25500.0);
    }

    private static Status waiting(TradingMode mode, Trigger... triggers) {
        return new Status(499L, "Cup", mode, "NIFTY 50", State.WAITING, "", 25504.0, List.of(triggers), null, null,
                LocalTime.of(9, 20), LocalTime.of(14, 0));
    }

    @Test
    void announcesOnceWhenALevelGoesFromNotArmedToArmed() {
        var r = alerts(null, null, null);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030)).isEmpty();
        var due = r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030);
        assertThat(due).hasSize(1);
        assertThat(due.get(0).title()).isEqualTo("PAPER · NIFTY #499 PE armed again below 25,533");
        assertThat(due.get(0).body())
                .startsWith("A 5-min close below 25,533 buys PE. No new entries after 14:00.")
                .contains("No real order (paper).");
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();   // still armed: no repeat
    }

    @Test
    void aLevelFirstSeenArmedIsNotAnnounced() {
        assertThat(alerts(null, null, null).alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();
    }

    @Test
    void aLevelIsAnnouncedAtMostOncePerDayEvenIfItDropsAndReArms() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).hasSize(1);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();
    }

    @Test
    void aReArmThatPassesThroughBeforeTheWindowIsAnnounced() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(BEFORE_WINDOW))), TUE_1030)).isEmpty();
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).hasSize(1);
    }

    @Test
    void usersAreTrackedSeparately() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(8L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).hasSize(1);
    }

    @Test
    void aLiveAlertNamesTheGatesItDoesNotCheck() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.LIVE, pe(NOT_ARMED))), TUE_1030);
        var due = r.alerts(7L, List.of(waiting(TradingMode.LIVE, pe(INSIDE))), TUE_1030);
        assertThat(due.get(0).body()).contains("Live order only if live trading, live access, max day loss and kill switch allow it.");
    }

    @Test
    void theLastCandleBeforeTheCutoffIsSaid() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1356);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1356).get(0).body())
                .contains("Last entry candle: 13:55–14:00");
    }

    @Test
    void stoppedOrFinishedStrategiesAreNotAnnounced() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        var done = new Status(499L, "Cup", TradingMode.PAPER, "NIFTY 50", State.DONE, "", 25504.0, List.of(pe(INSIDE)), null, null,
                LocalTime.of(9, 20), LocalTime.of(14, 0));
        assertThat(r.alerts(7L, List.of(done), TUE_1030)).isEmpty();
    }

    @Test
    void aLevelNotArmedTheDayBeforeIsNotAnnouncedOnTheNextDaysFirstSighting() {
        // Through check(), which is where the day reset lives: Tuesday not armed, Wednesday's first look already armed.
        PushService push = mock(PushService.class);
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(true);
        when(push.enabled()).thenReturn(true);
        when(push.subscribedUsers()).thenReturn(List.of(7L));
        when(statuses.forUser(7L)).thenReturn(List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))),
                List.of(waiting(TradingMode.PAPER, pe(INSIDE))));
        var r = alerts(push, statuses, days);
        r.check(TUE_1030);
        r.check(WED_1030);
        verify(push, never()).notify(eq(7L), any(Alert.class));
    }

    @Test
    void theLastCandleWarningStartsAtTheLastFiveMinutes() {
        Instant tue1354 = ZonedDateTime.of(2026, 12, 22, 13, 54, 0, 0, IST).toInstant();
        Instant tue1355 = ZonedDateTime.of(2026, 12, 22, 13, 55, 0, 0, IST).toInstant();
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), tue1354);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), tue1354).get(0).body()).doesNotContain("Last entry candle");
        r = alerts(null, null, null);
        r.alerts(8L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), tue1355);
        assertThat(r.alerts(8L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), tue1355).get(0).body()).contains("Last entry candle: 13:55–14:00");
    }

    @Test
    void theLastCandleIsDerivedFromEachStrategysOwnCutoff() {
        // A strategy whose entries end at 14:30: the last candle to buy in is 14:25-14:30, not 13:55-14:00.
        Instant tue1426 = ZonedDateTime.of(2026, 12, 22, 14, 26, 0, 0, IST).toInstant();
        Status late = new Status(499L, "Cup", TradingMode.PAPER, "NIFTY 50", State.WAITING, "", 25504.0, List.of(pe(INSIDE)), null, null,
                LocalTime.of(9, 20), LocalTime.of(14, 30));
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), tue1426);
        String body = r.alerts(7L, List.of(late), tue1426).get(0).body();
        assertThat(body).contains("Last entry candle: 14:25–14:30. No new entries after 14:30");
        assertThat(body).doesNotContain("13:55");
    }

    @Test
    void theAsOfMinuteIsTheCheckTime() {
        var r = alerts(null, null, null);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1356);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1356).get(0).body())
                .contains("Based on the 09:15 candle, as of 13:56.");
    }

    @Test
    void aFailedClaimForOneLevelDoesNotDropTheOthersInTheSameCheck() {
        // CE and PE re-arm in the same check; the PE claim fails once. The CE alert still goes; PE is kept for the next check.
        var failPe = new boolean[] {true};
        RearmAlerts r = new RearmAlerts(null, null, null, null, Clock.systemUTC()) {
            @Override boolean claim(String key, LocalDate today) {
                if (key.contains("|PE|") && failPe[0]) { failPe[0] = false; throw new IllegalStateException("db down"); }
                return claimed.add(key);
            }
        };
        Trigger ce = new Trigger("CE", 25600, -96, 25400.0, null, NOT_ARMED, "09:15", 25700.0);
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED), ce)), TUE_1030);
        var first = r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE), new Trigger("CE", 25600, 0, 25400.0, null, INSIDE, "09:15", 25500.0))), TUE_1030);
        assertThat(first).hasSize(1);
        assertThat(first.get(0).title()).contains("CE");
        var next = r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030);
        assertThat(next).hasSize(1);
        assertThat(next.get(0).title()).contains("PE");
    }

    @Test
    void aFailedDatabaseClaimKeepsTheFlagSoTheNextCheckRetries() {
        var failOnce = new boolean[] {true};
        RearmAlerts r = new RearmAlerts(null, null, null, null, Clock.systemUTC()) {
            @Override boolean claim(String key, LocalDate today) {
                if (failOnce[0]) { failOnce[0] = false; throw new IllegalStateException("db down"); }
                return claimed.add(key);
            }
        };
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();   // claim failed: kept
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).hasSize(1);
    }

    @Test
    void aFailedMemoryWriteIsRetriedAndNotCountedUntilItSucceeds() {
        var failOnce = new boolean[] {true};
        RearmAlerts r = new RearmAlerts(null, null, null, null, Clock.systemUTC()) {
            @Override void markNotArmed(String key, LocalDate today) {
                if (failOnce[0]) { failOnce[0] = false; throw new IllegalStateException("db down"); }
            }
            @Override boolean claim(String key, LocalDate today) { return claimed.add(key); }
        };
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);   // the write fails: not counted yet
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();   // first seen armed: no news
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);   // the retry succeeds
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).hasSize(1);
    }

    @Test
    void aFailedMemoryClearAfterTheAlertDoesNotSendItTwice() {
        RearmAlerts r = new RearmAlerts(null, null, null, null, Clock.systemUTC()) {
            @Override void forgetNotArmed(String key, LocalDate today) { throw new IllegalStateException("db down"); }
            @Override boolean claim(String key, LocalDate today) { return claimed.add(key); }
        };
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).hasSize(1);   // sent once
        r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), TUE_1030);
        assertThat(r.alerts(7L, List.of(waiting(TradingMode.PAPER, pe(INSIDE))), TUE_1030)).isEmpty();   // claimed today: not again
    }

    @Test
    void checkDoesNothingOnANonTradingDay() {
        PushService push = mock(PushService.class);
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(false);
        alerts(push, statuses, days).check(TUE_1030);
        verify(statuses, never()).forUser(anyLong());
    }

    @Test
    void checkDoesNothingWhenPushIsOff() {
        PushService push = mock(PushService.class);
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(true);
        when(push.enabled()).thenReturn(false);
        alerts(push, statuses, days).check(TUE_1030);
        verify(statuses, never()).forUser(anyLong());
    }

    @Test
    void oneUsersFailureDoesNotStopTheOthers() {
        PushService push = mock(PushService.class);
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(true);
        when(push.enabled()).thenReturn(true);
        when(push.subscribedUsers()).thenReturn(List.of(1L, 2L));
        when(statuses.forUser(1L)).thenThrow(new IllegalStateException("db down"));
        when(statuses.forUser(2L)).thenReturn(List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))),
                List.of(waiting(TradingMode.PAPER, pe(INSIDE))));
        var r = alerts(push, statuses, days);
        r.check(TUE_1030);
        r.check(TUE_1030);
        verify(push, times(1)).notify(eq(2L), any(Alert.class));
    }

    @Test
    void theAlertIsAnnouncedAgainOnTheNextTradingDay() {
        PushService push = mock(PushService.class);
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(true);
        when(push.enabled()).thenReturn(true);
        when(push.subscribedUsers()).thenReturn(List.of(2L));
        when(statuses.forUser(2L)).thenReturn(
                List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), List.of(waiting(TradingMode.PAPER, pe(INSIDE))),
                List.of(waiting(TradingMode.PAPER, pe(NOT_ARMED))), List.of(waiting(TradingMode.PAPER, pe(INSIDE))));
        var r = alerts(push, statuses, days);
        r.check(TUE_1030);
        r.check(TUE_1030);
        r.check(WED_1030);
        r.check(WED_1030);
        verify(push, times(2)).notify(eq(2L), any(Alert.class));
    }
}
