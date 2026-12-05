package com.tradeanalysis.strategy.trading;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EgressGroupsTest {

    @Test
    void parsesGroupsAndAlwaysHasTheDefault() {
        EgressGroups g = new EgressGroups(" B=10.160.0.10:8888@34.1.2.3 , C=proxy-c:3128@34.5.6.7 ", "34.14.193.35");
        assertThat(g.all()).extracting(EgressGroups.Group::name).containsExactly("default", "B", "C");
        assertThat(g.find(null)).get().satisfies(d -> {
            assertThat(d.direct()).isTrue();
            assertThat(d.publicIp()).isEqualTo("34.14.193.35");
        });
        assertThat(g.find("  ")).get().extracting(EgressGroups.Group::name).isEqualTo("default");
        assertThat(g.find("B")).get().satisfies(b -> {
            assertThat(b.direct()).isFalse();
            assertThat(b.proxyHost()).isEqualTo("10.160.0.10");
            assertThat(b.proxyPort()).isEqualTo(8888);
            assertThat(b.publicIp()).isEqualTo("34.1.2.3");
        });
        assertThat(g.find("D")).isEmpty();
    }

    @Test
    void noGroupsConfiguredMeansOnlyTheDefault() {
        EgressGroups g = new EgressGroups("", "");
        assertThat(g.all()).extracting(EgressGroups.Group::name).containsExactly("default");
        assertThat(g.find(null).orElseThrow().publicIp()).isNull();
    }

    @Test
    void refusesBadSpecs() {
        assertThatThrownBy(() -> new EgressGroups("B=10.0.0.1", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EgressGroups("default=10.0.0.1:8888@1.2.3.4", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EgressGroups("B=10.0.0.1:8888@1.2.3.4,B=10.0.0.2:8888@1.2.3.5", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EgressGroups("B=10.0.0.1:99999@1.2.3.4", "")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aUsersKiteCallsLeaveThroughTheirGroupsProxy() throws Exception {
        try (FakeProxy proxyB = new FakeProxy(FakeProxy.JSON_OK)) {
            EgressGroups egress = new EgressGroups("B=127.0.0.1:" + proxyB.port() + "@34.1.2.3", "34.14.193.35");
            AppUserRepository users = mock(AppUserRepository.class);
            AppUser inB = new AppUser("family-b", null, null);
            inB.setEgressGroup("B");
            when(users.findById(7L)).thenReturn(Optional.of(inB));
            KiteAccounts accounts = kiteAccounts(egress, users, "http://kite.example");

            String body = accounts.httpFor(7L).get().uri("/user/profile").retrieve().body(String.class);

            assertThat(body).contains("B");
            assertThat(proxyB.requestLines).singleElement().asString()
                    .startsWith("GET http://kite.example/user/profile");   // went to the proxy, not straight to Kite
        }
    }

    @Test
    void aUserInAGroupThisServerDoesNotHaveGetsNoClientAtAll() {
        EgressGroups egress = new EgressGroups("", "34.14.193.35");
        AppUserRepository users = mock(AppUserRepository.class);
        AppUser inC = new AppUser("family-c", null, null);
        inC.setEgressGroup("C");
        when(users.findById(8L)).thenReturn(Optional.of(inC));
        KiteAccounts accounts = kiteAccounts(egress, users, "http://kite.example");

        assertThatThrownBy(() -> accounts.httpFor(8L))   // never a fallback to the default IP
                .isInstanceOf(TradingException.class).hasMessageContaining("group C isn't set up");
    }

    @Test
    void theDefaultGroupGoesDirect() throws Exception {
        try (FakeProxy unused = new FakeProxy(FakeProxy.JSON_OK)) {
            EgressGroups egress = new EgressGroups("B=127.0.0.1:" + unused.port() + "@34.1.2.3", "34.14.193.35");
            AppUserRepository users = mock(AppUserRepository.class);
            when(users.findById(1L)).thenReturn(Optional.of(new AppUser("usha", null, null)));
            KiteAccounts accounts = kiteAccounts(egress, users, "http://127.0.0.1:1");

            assertThatThrownBy(() -> accounts.httpFor(1L).get().uri("/user/profile").retrieve().body(String.class))
                    .isInstanceOf(RuntimeException.class);   // tried the (closed) Kite address itself
            assertThat(unused.requestLines).isEmpty();      // and not B's proxy
        }
    }

    private static KiteAccounts kiteAccounts(EgressGroups egress, AppUserRepository users, String baseUrl) {
        return new KiteAccounts(mock(JdbcTemplate.class), mock(KiteSecrets.class), mock(KiteApi.class), users, new ObjectMapper(),
                RestClient.builder(), Clock.systemUTC(), egress, baseUrl, "https://kite.zerodha.com/connect/login",
                mock(KiteLoginSharing.class));
    }
}
