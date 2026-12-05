package com.tradeanalysis.marketdata.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Single Kite login: when a user's own Kite login uses this platform's app, strategy-service stores that session in
 * kite_session. This picks it up within half a minute, so market data needs no second login that day.
 */
@Component
public class KiteSessionWatcher {

    private static final Logger log = LoggerFactory.getLogger(KiteSessionWatcher.class);

    private final KiteCredentials credentials;
    private final KiteInstrumentCache instruments;

    public KiteSessionWatcher(KiteCredentials credentials, KiteInstrumentCache instruments) {
        this.credentials = credentials; this.instruments = instruments;
    }

    @Scheduled(fixedDelayString = "${kite.session-reload-ms:30000}", initialDelayString = "${kite.session-reload-ms:30000}")
    public void reload() {
        try {
            if (!credentials.reloadFromStore()) return;
            log.info("KITE_SESSION_SHARED market data now uses the latest stored Kite login");
            instruments.refresh();
        } catch (RuntimeException e) {
            log.warn("KITE_SESSION reload failed: {}", e.getMessage());
        }
    }
}
