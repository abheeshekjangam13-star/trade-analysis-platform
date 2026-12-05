package com.tradeanalysis.strategy.trading;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One daily Kite login for market data and a user's own account when both use the same Kite app and Kite user (as
 * Usha's app serves market data): a user's login is stored as the market-data session too (market-data-service picks
 * it up from kite_session within half a minute), and an admin's login on Market Data is saved to the user whose own
 * account is that same app and Kite user. Other users' apps are never touched.
 */
@Component
public class KiteLoginSharing {

    private static final Logger log = LoggerFactory.getLogger(KiteLoginSharing.class);

    private final JdbcTemplate jdbc;
    private final KiteSecrets secrets;
    private final Clock clock;
    private final String configuredKey;

    public KiteLoginSharing(JdbcTemplate jdbc, KiteSecrets secrets, Clock clock,
                            @Value("${kite.platform-api-key:}") String configuredKey) {
        this.jdbc = jdbc; this.secrets = secrets; this.clock = clock;
        this.configuredKey = configuredKey == null ? "" : configuredKey.trim();
    }

    /** The market-data app's key: KITE_API_KEY when given, else the one of the stored market-data session. */
    String platformKey() {
        if (!configuredKey.isEmpty()) return configuredKey;
        try {
            List<String> k = jdbc.queryForList("SELECT api_key FROM kite_session WHERE id = 1", String.class);
            return k.isEmpty() ? "" : k.get(0);
        } catch (org.springframework.dao.DataAccessException e) {
            return "";   // kite_session not created yet
        }
    }

    /**
     * After a user's own Kite login: when it is the market-data app, market data uses this login too. {@code at} must
     * be the time stored on the user's account, so {@link #pullMarketDataLogin} doesn't copy it straight back.
     */
    public boolean shareUserLogin(String apiKey, String accessToken, String kiteUserId, String kiteUserName, Instant at) {
        if (apiKey == null || accessToken == null || !apiKey.equals(platformKey())) return false;
        Timestamp t = Timestamp.from(at);
        int n = jdbc.update("UPDATE kite_session SET api_key = ?, access_token = ?, user_id = ?, user_name = ?, updated_at = ? WHERE id = 1",
                apiKey, accessToken, kiteUserId, kiteUserName, t);
        if (n == 0)
            jdbc.update("INSERT INTO kite_session (id, api_key, access_token, user_id, user_name, updated_at) VALUES (1, ?, ?, ?, ?, ?)",
                    apiKey, accessToken, kiteUserId, kiteUserName, t);
        log.info("KITE_LOGIN_SHARED user login of {} now also serves market data", kiteUserId);
        return true;
    }

    /**
     * An admin's newer login on Market Data, with the app and Kite user of a user's own account, becomes that user's
     * login too. Returns how many accounts were updated.
     */
    @Scheduled(fixedDelayString = "${kite.session-share-ms:30000}", initialDelayString = "${kite.session-share-ms:30000}")
    public void share() {
        pushUserLogin();
        pullMarketDataLogin();
    }

    /**
     * A user's own login on the market-data app that is newer than market data's (made before sharing was switched
     * on, or while it failed) becomes market data's session. Returns true when it did.
     */
    public boolean pushUserLogin() {
        try {
            String key = platformKey();
            if (key.isEmpty()) return false;
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT k.access_token_enc, k.kite_user_id, k.kite_user_name, k.token_updated_at FROM kite_account k "
                            + "WHERE k.api_key = ? AND k.access_token_enc IS NOT NULL AND k.token_updated_at IS NOT NULL "
                            + "AND NOT EXISTS (SELECT 1 FROM kite_session s WHERE s.id = 1 AND s.updated_at >= k.token_updated_at) "
                            + "ORDER BY k.token_updated_at DESC", key);
            if (rows.isEmpty()) return false;
            Map<String, Object> r = rows.get(0);
            return shareUserLogin(key, secrets.decrypt((String) r.get("access_token_enc")), (String) r.get("kite_user_id"),
                    (String) r.get("kite_user_name"), instant(r.get("token_updated_at")));
        } catch (RuntimeException e) {
            log.debug("KITE_LOGIN_SHARED push skipped: {}", e.getMessage());
            return false;
        }
    }

    private Instant instant(Object at) {
        return at instanceof Timestamp ts ? ts.toInstant()
                : at instanceof java.time.OffsetDateTime o ? o.toInstant() : clock.instant();
    }

    public int pullMarketDataLogin() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT api_key, access_token, user_id, updated_at FROM kite_session WHERE id = 1");
            if (rows.isEmpty()) return 0;
            Map<String, Object> s = rows.get(0);
            if (s.get("user_id") == null || s.get("access_token") == null) return 0;
            Object at = s.get("updated_at");
            Timestamp when = at instanceof Timestamp ts ? ts
                    : at instanceof java.time.OffsetDateTime o ? Timestamp.from(o.toInstant()) : Timestamp.from(clock.instant());
            int n = jdbc.update("UPDATE kite_account SET access_token_enc = ?, token_updated_at = ?, updated_at = ? "
                            + "WHERE api_key = ? AND kite_user_id = ? AND (token_updated_at IS NULL OR token_updated_at < ?)",
                    secrets.encrypt((String) s.get("access_token")), when, Timestamp.from(clock.instant()),
                    s.get("api_key"), s.get("user_id"), when);
            if (n > 0) log.info("KITE_LOGIN_SHARED market-data login of {} saved to {} user account(s)", s.get("user_id"), n);
            return n;
        } catch (org.springframework.dao.DataAccessException e) {
            log.debug("KITE_LOGIN_SHARED skipped: {}", e.getMessage());
            return 0;
        }
    }
}
