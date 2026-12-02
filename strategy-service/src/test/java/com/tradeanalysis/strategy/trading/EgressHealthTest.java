package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.notify.EmailService;
import com.tradeanalysis.strategy.notify.PushService;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import com.tradeanalysis.strategy.user.Plan;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EgressHealthTest {

    private final AppUserRepository users = mock(AppUserRepository.class);
    private final PushService push = mock(PushService.class);
    private final EmailService email = mock(EmailService.class);
    private final TradingDays days = mock(TradingDays.class);

    private AppUser admin() {
        AppUser a = mock(AppUser.class);
        when(a.getId()).thenReturn(1L);
        when(a.isAdmin()).thenReturn(true);
        when(a.getStatus()).thenReturn(AppUser.Status.ACTIVE);
        when(a.getUsername()).thenReturn("admin");
        return a;
    }

    private EgressHealth health(EgressGroups groups, Clock clock) {
        return new EgressHealth(groups, users, push, email, days, clock, "api.kite.trade:443", 2000);
    }

    @Test
    void aProxyThatStopsTunnellingIsDownAndAdminsHearItOnceThenWhenItIsBack() throws Exception {
        try (FakeProxy proxy = new FakeProxy(FakeProxy.TUNNEL_OK)) {
            AppUser admin = admin();
            AppUser member = new AppUser("family-b", null, null);
            member.setEgressGroup("B");
            when(users.findAll()).thenReturn(List.of(admin, member));
            EgressHealth h = health(new EgressGroups("B=127.0.0.1:" + proxy.port() + "@34.1.2.3", ""), Clock.systemUTC());

            h.checkAll();
            assertThat(h.down("B")).isFalse();
            assertThat(proxy.requestLines).singleElement().asString().isEqualTo("CONNECT api.kite.trade:443 HTTP/1.1");
            verifyNoInteractions(push, email);

            proxy.respond(FakeProxy.FORBIDDEN);
            h.checkAll();
            h.checkAll();   // still down: no second alert
            assertThat(h.down("B")).isTrue();
            assertThat(h.state("B").error()).contains("403");
            verify(push, times(1)).notify(eq(1L), argThat(a -> a.title().contains("down") && a.body().contains("family-b")));
            verify(email, times(1)).egressDown(eq("B"), eq("34.1.2.3"), contains("403"), eq(List.of("family-b")));

            proxy.respond(FakeProxy.TUNNEL_OK);
            h.checkAll();
            assertThat(h.down("B")).isFalse();
            verify(push).notify(eq(1L), argThat(a -> a.title().contains("back up")));
        }
    }

    @Test
    void anUnreachableProxyIsDown() {
        when(users.findAll()).thenReturn(List.of());
        EgressHealth h = health(new EgressGroups("B=127.0.0.1:1@34.1.2.3", ""), Clock.systemUTC());
        h.checkAll();
        assertThat(h.down("B")).isTrue();
        assertThat(h.state("B").error()).contains("unreachable");
        assertThat(h.down(null)).isFalse();   // the default group is this server itself
    }

    @Test
    void noChecksOutsideMarketHours() throws Exception {
        try (FakeProxy proxy = new FakeProxy(FakeProxy.TUNNEL_OK)) {
            when(days.isTradingDay(any())).thenReturn(true);
            Clock evening = Clock.fixed(Instant.parse("2026-12-02T14:00:00Z"), ZoneId.of("UTC"));   // 19:30 IST
            health(new EgressGroups("B=127.0.0.1:" + proxy.port() + "@34.1.2.3", ""), evening).scheduled();
            assertThat(proxy.requestLines).isEmpty();

            Clock morning = Clock.fixed(Instant.parse("2026-12-02T04:30:00Z"), ZoneId.of("UTC"));   // 10:00 IST
            health(new EgressGroups("B=127.0.0.1:" + proxy.port() + "@34.1.2.3", ""), morning).scheduled();
            assertThat(proxy.requestLines).hasSize(1);
        }
    }

    // ---- live refusal and moving users between groups -------------------------------------------------------------

    @Test
    void liveTradingIsRefusedWhenTheUsersGroupIsMissingOrDown() {
        KiteAccounts kite = mock(KiteAccounts.class);
        AngelAccounts angel = mock(AngelAccounts.class);
        EgressHealth h = mock(EgressHealth.class);
        BrokerAccounts accounts = new BrokerAccounts(kite, angel, users, Clock.systemUTC(),
                new EgressGroups("B=10.160.0.10:8888@34.1.2.3", "34.14.193.35"), h);
        AppUser u = mock(AppUser.class);
        when(u.effectivePlan(any())).thenReturn(Plan.PREMIUM);
        when(users.findById(5L)).thenReturn(Optional.of(u));
        when(kite.hasOwnAccount(5L)).thenReturn(true);

        when(u.getEgressGroup()).thenReturn(null);
        assertThat(accounts.liveRefusal(5L)).isNull();                          // default group: fine

        when(u.getEgressGroup()).thenReturn("B");
        assertThat(accounts.liveRefusal(5L)).isNull();                          // B configured and answering
        when(h.down("B")).thenReturn(true);
        assertThat(accounts.liveRefusal(5L)).contains("Trading IP B is unreachable");

        when(u.getEgressGroup()).thenReturn("Z");
        assertThat(accounts.liveRefusal(5L)).contains("group Z isn't set up");

        when(u.isAdmin()).thenReturn(true);                                     // admins on their own account too
        assertThat(accounts.liveRefusal(5L)).contains("group Z isn't set up");
    }

    @Test
    void aUserWithLiveStrategiesOrOpenLivePositionsCantChangeGroup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TradingIps ips = new TradingIps(new EgressGroups("B=10.160.0.10:8888@34.1.2.3", ""), mock(EgressHealth.class),
                users, jdbc, mock(TradingService.class));
        AppUser u = new AppUser("priya", null, null);
        when(users.findById(9L)).thenReturn(Optional.of(u));
        when(users.findAll()).thenReturn(List.of(u));

        when(jdbc.queryForObject(contains("strategy_user_mode"), eq(Integer.class), eq(9L))).thenReturn(1);
        assertThatThrownBy(() -> ips.setUserGroup(9L, "B")).hasMessageContaining("LIVE strategies");

        when(jdbc.queryForObject(contains("strategy_user_mode"), eq(Integer.class), eq(9L))).thenReturn(0);
        when(jdbc.queryForObject(contains("live_position"), eq(Integer.class), eq(9L))).thenReturn(2);
        assertThatThrownBy(() -> ips.setUserGroup(9L, "B")).hasMessageContaining("open live positions");
        verify(users, never()).save(any());

        when(jdbc.queryForObject(contains("live_position"), eq(Integer.class), eq(9L))).thenReturn(0);
        assertThatThrownBy(() -> ips.setUserGroup(9L, "Z")).hasMessageContaining("No trading IP group Z");
        ips.setUserGroup(9L, "B");
        assertThat(u.getEgressGroup()).isEqualTo("B");
        ips.setUserGroup(9L, "default");
        assertThat(u.getEgressGroup()).isNull();
    }
}
