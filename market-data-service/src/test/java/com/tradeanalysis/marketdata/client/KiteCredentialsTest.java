package com.tradeanalysis.marketdata.client;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Market data picks up a login strategy-service stored for this same app (one daily Kite login). */
class KiteCredentialsTest {

    private static KiteSessionStore.Session session(String key, String token) {
        return new KiteSessionStore.Session(key, token, "EZT539", "Usha", Instant.now());
    }

    @Test
    void usesANewerStoredLoginOfTheSameApp() {
        KiteSessionStore store = mock(KiteSessionStore.class);
        when(store.load()).thenReturn(Optional.of(session("platkey", "tok-1")));
        KiteCredentials c = new KiteCredentials("platkey", "secret", "", store);
        assertThat(c.getAccessToken()).isEqualTo("tok-1");
        assertThat(c.reloadFromStore()).isFalse();                  // unchanged

        when(store.load()).thenReturn(Optional.of(session("platkey", "tok-2")));
        assertThat(c.reloadFromStore()).isTrue();
        assertThat(c.getAccessToken()).isEqualTo("tok-2");
        verify(store, never()).save(any(), any(), any(), any());    // nothing written back
    }

    @Test
    void ignoresAnotherAppsLogin() {
        KiteSessionStore store = mock(KiteSessionStore.class);
        when(store.load()).thenReturn(Optional.of(session("platkey", "tok-1")));
        KiteCredentials c = new KiteCredentials("platkey", "secret", "", store);
        when(store.load()).thenReturn(Optional.of(session("otherkey", "tok-x")));
        assertThat(c.reloadFromStore()).isFalse();
        assertThat(c.getAccessToken()).isEqualTo("tok-1");
    }
}
