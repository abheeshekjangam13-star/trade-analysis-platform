package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.notify.EmailService;
import com.tradeanalysis.strategy.notify.PushService;
import com.tradeanalysis.strategy.notify.PushService.Alert;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Checks every proxy IP group ({@link EgressGroups}) once a minute in market hours: a CONNECT tunnel through the proxy to
 * the broker's API host must open. A group that fails is "down": its users get no new live entries
 * ({@link BrokerAccounts#liveRefusal}) and the admins get a phone alert and an email naming the users affected; exits
 * still try (through the same proxy, never another IP), so an admin may have to close those positions in Kite. A group
 * that answers again is "up" and the admins hear that too.
 */
@Component
public class EgressHealth {

    private static final Logger log = LoggerFactory.getLogger(EgressHealth.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime FROM = LocalTime.of(8, 45), TO = LocalTime.of(15, 45);

    /** Last check of one group: up, when, and why not. */
    public record State(boolean up, Instant checkedAt, String error) {}

    private final EgressGroups groups;
    private final AppUserRepository users;
    private final PushService push;
    private final EmailService email;
    private final TradingDays days;
    private final Clock clock;
    private final String targetHost;
    private final int timeoutMs;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    public EgressHealth(EgressGroups groups, AppUserRepository users, PushService push, EmailService email,
                        TradingDays days, Clock clock,
                        @Value("${egress.health.target:api.kite.trade:443}") String target,
                        @Value("${egress.health.timeout-ms:5000}") int timeoutMs) {
        this.groups = groups; this.users = users; this.push = push; this.email = email; this.days = days; this.clock = clock;
        this.targetHost = target; this.timeoutMs = timeoutMs;
    }

    /** True only after a failed check (never checked = not down). The default group is never down here. */
    public boolean down(String egressGroup) {
        State s = states.get(EgressGroups.nameOf(egressGroup));
        return s != null && !s.up();
    }

    /** The last check of this group, or null if never checked (or the default group). */
    public State state(String egressGroup) { return states.get(EgressGroups.nameOf(egressGroup)); }

    @Scheduled(fixedDelayString = "${egress.health.interval-ms:60000}", initialDelayString = "${egress.health.initial-delay-ms:30000}")
    public void scheduled() {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(IST));
        if (!days.isTradingDay(now.toLocalDate()) || now.toLocalTime().isBefore(FROM) || now.toLocalTime().isAfter(TO)) return;
        checkAll();
    }

    /** Checks every proxy group now (also when an admin opens the list) and alerts on changes. */
    public void checkAll() {
        for (EgressGroups.Group g : groups.all()) {
            if (g.direct()) continue;
            String error = probe(g);
            State before = states.get(g.name());
            State after = new State(error == null, clock.instant(), error);
            states.put(g.name(), after);
            boolean wasUp = before == null || before.up();
            if (wasUp && !after.up()) wentDown(g, error);
            else if (!wasUp && after.up()) cameBack(g);
        }
    }

    /** Opens a CONNECT tunnel through the group's proxy to the broker host; null if it opened, else why not. */
    String probe(EgressGroups.Group g) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(g.proxyHost(), g.proxyPort()), timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream out = s.getOutputStream();
            out.write(("CONNECT " + targetHost + " HTTP/1.1\r\nHost: " + targetHost + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String status = statusLine(s.getInputStream());
            if (status.matches("HTTP/1\\.[01] 200.*")) return null;
            return "proxy answered: " + status;
        } catch (IOException e) {
            return "proxy " + g.proxyHost() + ":" + g.proxyPort() + " unreachable: " + e.getMessage();
        }
    }

    private static String statusLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != -1 && c != '\n' && b.length() < 200; ) if (c != '\r') b.append((char) c);
        return b.toString();
    }

    private void wentDown(EgressGroups.Group g, String error) {
        List<String> affected = members(g.name());
        log.error("EGRESS_DOWN group={} ip={} error={} users={}", g.name(), g.publicIp(), error, affected);
        String body = "Trading IP " + g.name() + " (" + g.publicIp() + ") is unreachable: no new live entries for "
                + (affected.isEmpty() ? "its users" : String.join(", ", affected))
                + ". Exits keep retrying through it; if it stays down, close their open positions in Kite.";
        alertAdmins(new Alert("⚠️ Trading IP " + g.name() + " down", body, "/trading", "egress-" + g.name(), 4 * 3600));
        try {
            email.egressDown(g.name(), g.publicIp(), error, affected);
        } catch (RuntimeException e) {
            log.warn("EGRESS_DOWN email for group {} not queued: {}", g.name(), e.getMessage());
        }
    }

    private void cameBack(EgressGroups.Group g) {
        log.warn("EGRESS_UP group={} ip={}", g.name(), g.publicIp());
        alertAdmins(new Alert("Trading IP " + g.name() + " back up", "Trading IP " + g.name() + " (" + g.publicIp()
                + ") answers again: its users can enter live trades.", "/trading", "egress-" + g.name(), 4 * 3600));
    }

    private void alertAdmins(Alert a) {
        for (AppUser u : users.findAll()) {
            if (!u.isAdmin() || u.getStatus() != AppUser.Status.ACTIVE) continue;
            try {
                push.notify(u.getId(), a);
            } catch (RuntimeException e) {
                log.warn("EGRESS alert to admin {} not sent: {}", u.getId(), e.getMessage());
            }
        }
    }

    /** Usernames of the users in this group. */
    private List<String> members(String group) {
        return users.findAll().stream().filter(u -> group.equals(EgressGroups.nameOf(u.getEgressGroup())))
                .map(AppUser::getUsername).sorted().toList();
    }
}
