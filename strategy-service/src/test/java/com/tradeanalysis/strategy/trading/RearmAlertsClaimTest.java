package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.notify.PushService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.tradeanalysis.strategy.trading.StrategyStatusService.State;
import com.tradeanalysis.strategy.trading.StrategyStatusService.Status;
import com.tradeanalysis.strategy.trading.StrategyStatusService.Trigger;
import com.tradeanalysis.strategy.trading.TradingMode;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The once-a-day guard against the real table (Flyway V50 on H2, PostgreSQL mode): survives a restart, which is a new instance. */
@SpringBootTest
@ActiveProfiles("it")
class RearmAlertsClaimTest {

    @Autowired JdbcTemplate jdbc;
    @MockitoBean PushService push;

    @Test
    void aLevelSeenNotArmedIsStillRememberedAfterARestart() {
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        Instant tue = ZonedDateTime.of(2026, 12, 22, 10, 30, 0, 0, ist).toInstant();
        long user = 900_000L + (System.nanoTime() % 90_000);   // a user id this test owns, so the rows don't collide
        Trigger notArmed = new Trigger("PE", 25533, -29, 25600.0, null, Trigger.NOT_ARMED, "09:15", 25500.0);
        Trigger inside = new Trigger("PE", 25533, 7, 25600.0, null, Trigger.INSIDE, "09:20", 25540.0);
        Status waiting = status(notArmed);
        // Before the restart: the level is seen NOT ARMED, and that is written to the table.
        new RearmAlerts(push, null, null, jdbc, Clock.systemUTC()).alerts(user, List.of(waiting), tue);
        // After the restart: a new instance loads today's memory on its first check, then sees the level armed again.
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(true);
        when(push.enabled()).thenReturn(true);
        when(push.subscribedUsers()).thenReturn(List.of(user));
        when(statuses.forUser(user)).thenReturn(List.of(status(inside)));
        new RearmAlerts(push, statuses, days, jdbc, Clock.systemUTC()).check(tue);
        verify(push, times(1)).notify(eq(user), any());
    }

    @Test
    void aLevelSeenNotArmedOnAnEarlierDayIsNotRememberedToday() {
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        Instant tue = ZonedDateTime.of(2026, 12, 22, 10, 30, 0, 0, ist).toInstant();
        Instant wed = ZonedDateTime.of(2026, 12, 23, 10, 30, 0, 0, ist).toInstant();
        long user = 800_000L + (System.nanoTime() % 90_000);
        Trigger notArmed = new Trigger("PE", 25533, -29, 25600.0, null, Trigger.NOT_ARMED, "09:15", 25500.0);
        Trigger inside = new Trigger("PE", 25533, 7, 25600.0, null, Trigger.INSIDE, "09:20", 25540.0);
        new RearmAlerts(push, null, null, jdbc, Clock.systemUTC()).alerts(user, List.of(status(notArmed)), tue);   // Tuesday's row
        // Wednesday's first check: Tuesday's memory is not loaded, so an armed level is not news.
        StrategyStatusService statuses = mock(StrategyStatusService.class);
        TradingDays days = mock(TradingDays.class);
        when(days.isTradingDay(any())).thenReturn(true);
        when(push.enabled()).thenReturn(true);
        when(push.subscribedUsers()).thenReturn(List.of(user));
        when(statuses.forUser(user)).thenReturn(List.of(status(inside)));
        new RearmAlerts(push, statuses, days, jdbc, Clock.systemUTC()).check(wed);
        verify(push, never()).notify(eq(user), any());
    }

    @Test
    void theNextDaysRowsAreNotLoadedAsTodaysMemory() {
        // Isolates the SELECT's day filter: a row dated after today must not be loaded (the purge only deletes earlier days).
        String key = "future-test|" + System.nanoTime();
        jdbc.update("INSERT INTO rearm_not_armed (not_armed_key, not_armed_day) VALUES (?, ?)", key, LocalDate.of(2026, 12, 24));
        assertThat(new RearmAlerts(push, null, null, jdbc, Clock.systemUTC()).loadNotArmed(LocalDate.of(2026, 12, 23))).doesNotContain(key);
    }

    @Test
    void anEarlierDaysRowIsPurgedWhenTodayLoads() {
        // Isolates the purge: yesterday's row is deleted by today's load, even if the SELECT filtered it out anyway.
        String key = "purge-test|" + System.nanoTime();
        jdbc.update("INSERT INTO rearm_not_armed (not_armed_key, not_armed_day) VALUES (?, ?)", key, LocalDate.of(2026, 12, 22));
        new RearmAlerts(push, null, null, jdbc, Clock.systemUTC()).loadNotArmed(LocalDate.of(2026, 12, 23));
        Integer left = jdbc.queryForObject("SELECT COUNT(*) FROM rearm_not_armed WHERE not_armed_key = ?", Integer.class, key);
        assertThat(left).isZero();
    }

    private static Status status(Trigger t) {
        return new Status(499L, "Cup", TradingMode.PAPER, "NIFTY 50", State.WAITING, "", 25504.0, List.of(t), null, null,
                LocalTime.of(9, 20), LocalTime.of(14, 0));
    }

    @Test
    void theDailyClaimIsTakenOnceEvenAcrossARestart() {
        String key = "claim-test|" + System.nanoTime();
        LocalDate day = LocalDate.of(2026, 12, 22);
        var first = new RearmAlerts(push, null, null, jdbc, Clock.systemUTC());
        assertThat(first.claim(key, day)).isTrue();
        assertThat(first.claim(key, day)).isFalse();
        var afterRestart = new RearmAlerts(push, null, null, jdbc, Clock.systemUTC());
        assertThat(afterRestart.claim(key, day)).isFalse();
    }
}
