package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.notify.PushService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.*;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The closed-position alert uses the Trading page's words for how a trade ended. */
class TradeAlertsClosedTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate TODAY = LocalDate.of(2026, 12, 14);

    static String titleFor(String reason, double pnl) {
        PushService push = mock(PushService.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq(String.class), any())).thenReturn(List.of("ORB"));
        TradeAlerts alerts = new TradeAlerts(push, jdbc, null, null, null, null, Clock.systemUTC());
        LivePosition p = new LivePosition(131L, 7L, TODAY, TradingMode.PAPER, "CE", "NIFTY26D1625250CE", 130,
                TODAY.atTime(9, 50).atZone(IST).toInstant(), 25254.6, 25200.0);
        p.closed(null, 25300.0, reason, pnl, null);
        alerts.positionClosed(p);
        ArgumentCaptor<PushService.Alert> sent = ArgumentCaptor.forClass(PushService.Alert.class);
        verify(push).notify(eq(7L), sent.capture());
        return sent.getValue().title();
    }

    @Test
    void aStopReadsAsOnTheCard() {
        assertThat(titleFor("SL_HIT", 1200.0)).isEqualTo("Stop hit in profit");
        assertThat(titleFor("SL_HIT", 0.2)).isEqualTo("Stopped at cost");
        assertThat(titleFor("SL_HIT", -900.0)).isEqualTo("Stop hit");
    }

    @Test
    void otherExitsHaveOneSeparator() {
        assertThat(titleFor("EARLY_EXIT", -400.0)).isEqualTo("Position closed · Early exit: went against the entry");
        assertThat(titleFor("TARGET_HIT", 2600.0)).isEqualTo("🎯 Target hit");
    }
}
