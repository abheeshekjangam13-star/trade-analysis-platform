package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import com.tradeanalysis.strategy.user.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Trading IP groups for people: which group each user's broker calls leave from ({@link EgressGroups}), each group's
 * public IP and health (ADMIN), and the IP a user registers on their own Kite / Angel One app.
 */
@Service
public class TradingIps {

    private static final Logger log = LoggerFactory.getLogger(TradingIps.class);

    public record Member(Long userId, String username, boolean liveAccess) {}

    /** One group: up null = not checked (always for the default group, which is this server itself). */
    public record GroupView(String name, String publicIp, String proxy, Boolean up, Instant checkedAt, String error, List<Member> users) {}

    /** groups: configured here; unknownGroups: groups users are in that this server doesn't have (they can't trade live). */
    public record Overview(List<GroupView> groups, Map<Long, String> userGroups, List<String> unknownGroups) {}

    /**
     * What a user registers on their own broker app. publicIp is set only for an IP that is really theirs: their own
     * group, set up on this server; or the "default" group (this server's own IP) for users on the live-access
     * allowlist, whose family that IP is registered to (sysgrow.in). pending = no IP of their own yet (new users are in
     * the default group): the user is told it is being set up instead of being shown a shared IP.
     */
    public record MyIp(String group, String publicIp, boolean configured, boolean pending) {}

    private final EgressGroups egress;
    private final EgressHealth health;
    private final AppUserRepository users;
    private final JdbcTemplate jdbc;
    private final TradingService trading;

    public TradingIps(EgressGroups egress, EgressHealth health, AppUserRepository users, JdbcTemplate jdbc, TradingService trading) {
        this.egress = egress; this.health = health; this.users = users; this.jdbc = jdbc; this.trading = trading;
    }

    /** Every group with its IP, health (checked now) and users (ADMIN). */
    public Overview overview() {
        trading.requireAdmin("see trading IPs");
        health.checkAll();
        List<AppUser> all = users.findAll();
        Map<Long, String> userGroups = new TreeMap<>();
        Map<String, List<Member>> members = new HashMap<>();
        for (AppUser u : all) {
            String g = EgressGroups.nameOf(u.getEgressGroup());
            if (u.getId() != null) userGroups.put(u.getId(), g);
            members.computeIfAbsent(g, k -> new ArrayList<>()).add(new Member(u.getId(), u.getUsername(), u.isLiveAccess()));
        }
        members.values().forEach(l -> l.sort(Comparator.comparing(Member::username)));
        List<GroupView> groups = new ArrayList<>();
        for (EgressGroups.Group g : egress.all()) {
            EgressHealth.State s = g.direct() ? null : health.state(g.name());
            groups.add(new GroupView(g.name(), g.publicIp(), g.direct() ? null : g.proxyHost() + ":" + g.proxyPort(),
                    s == null ? null : s.up(), s == null ? null : s.checkedAt(), s == null ? null : s.error(),
                    members.getOrDefault(g.name(), List.of())));
        }
        List<String> unknown = members.keySet().stream().filter(g -> egress.find(g).isEmpty()).sorted().toList();
        return new Overview(groups, userGroups, unknown);
    }

    /**
     * Moves a user to another IP group (ADMIN). Refused while they have LIVE strategies or open live positions: their
     * broker app must have the new group's IP registered before anything trades from it.
     */
    @Transactional
    public Overview setUserGroup(Long userId, String group) {
        trading.requireAdmin("change a user's trading IP");
        String name = EgressGroups.nameOf(group);
        if (!EgressGroups.validName(name)) throw new TradingException("Group names are letters, digits, - and _ (up to 32)");
        if (egress.find(name).isEmpty())
            throw new TradingException("No trading IP group " + name + " on this server (set it up in EGRESS_GROUPS first)");
        AppUser u = users.findById(userId).orElseThrow(() -> new TradingException(HttpStatus.NOT_FOUND, "No user " + userId));
        String before = EgressGroups.nameOf(u.getEgressGroup());
        if (before.equals(name)) return overview();
        Integer live = jdbc.queryForObject("SELECT COUNT(*) FROM strategy_user_mode WHERE user_id = ? AND mode = 'LIVE'", Integer.class, userId);
        if (live != null && live > 0)
            throw new TradingException(u.getUsername() + " has LIVE strategies: switch them to OFF or PAPER before changing their trading IP");
        Integer open = jdbc.queryForObject("SELECT COUNT(*) FROM live_position WHERE user_id = ? AND mode = 'LIVE' AND status = 'OPEN'", Integer.class, userId);
        if (open != null && open > 0)
            throw new TradingException(u.getUsername() + " has open live positions: wait until they are closed before changing their trading IP");
        u.setEgressGroup(EgressGroups.DEFAULT.equals(name) ? null : name);
        users.save(u);
        log.warn("EGRESS_GROUP user {} {} -> {} by user {}", userId, before, name, CurrentUser.id().orElse(null));
        return overview();
    }

    /** The caller's group and the IP to register on their own Kite / Angel One app. */
    public MyIp mine() {
        Long me = CurrentUser.id().orElseThrow(() -> new TradingException(HttpStatus.UNAUTHORIZED, "Log in first"));
        AppUser u = users.findById(me).orElse(null);
        String name = EgressGroups.nameOf(u == null ? null : u.getEgressGroup());
        Optional<EgressGroups.Group> g = egress.find(name);
        // The default group is this server's own IP: only the allowlisted live family it belongs to may see it as
        // theirs. Everyone else (every new user) has no IP of their own yet.
        boolean own = !EgressGroups.DEFAULT.equals(name) || (u != null && u.isLiveAccess());
        String ip = own ? g.map(EgressGroups.Group::publicIp).orElse(null) : null;
        return new MyIp(name, ip, g.isPresent(), ip == null);
    }
}
