package com.tradeanalysis.strategy.renewal;

import com.tradeanalysis.strategy.notify.EmailService;
import com.tradeanalysis.strategy.notify.PushService;
import com.tradeanalysis.strategy.trading.TradingException;
import com.tradeanalysis.strategy.trading.TradingIps;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import com.tradeanalysis.strategy.user.Plan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The admin Renewals page: money in (paid orders) against running costs, users' plans ending, and what the application
 * needs renewed (Kite Connect apps, cloud billing, domains, the HTTPS certificate, trading IPs). A daily job alerts the
 * admins (phone and email) 30, 7 and 1 days before each due date and on the day; for things that renew themselves
 * (domains on auto-renew, the certificate) only at 7, 1 and 0 days, when the automatic renewal looks stuck.
 */
@Service
public class RenewalService {

    private static final Logger log = LoggerFactory.getLogger(RenewalService.class);
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final List<Integer> MANUAL_STEPS = List.of(30, 7, 1, 0), AUTO_STEPS = List.of(7, 1, 0);
    private static final Set<String> KINDS = Set.of("KITE_APP", "CLOUD", "DOMAIN", "OTHER");
    private static final Set<String> REPEATS = Set.of("NONE", "MONTHLY", "YEARLY");
    private static final Set<String> PERIODS = Set.of("MONTH", "YEAR");

    public record UserPlan(Long userId, String username, String fullName, Plan plan, String planLabel, boolean live,
                           Instant endsAt, long daysLeft, long pricePaise) {}

    /**
     * One upkeep card. {@code id} is set for stored items (editable); {@code source} says where the date comes from:
     * MANUAL (entered here), RDAP (domain registry), TLS (the certificate) or HEALTH (trading IPs: no date, only health).
     */
    public record Upkeep(String key, Long id, String kind, String name, String detail, Long userId, LocalDate dueDate,
                         Long daysLeft, String source, String status, boolean ok, boolean needsDate,
                         Long costPaise, String costPeriod, String repeat) {}

    public record Month(String month, long earnedPaise, long costsPaise) {}

    public record Money(long earnedThisMonthPaise, long earnedLastMonthPaise, long costsThisMonthPaise,
                        long leftAfterCostsPaise, List<Month> months) {}

    public record Overview(LocalDate today, Money money, long expectedPaise, List<UserPlan> plans, List<Upkeep> upkeep) {}

    public record ItemRequest(String kind, String name, String detail, Long userId, LocalDate dueDate, String repeat,
                              Long costPaise, String costPeriod) {}

    private final JdbcTemplate jdbc;
    private final AppUserRepository users;
    private final RenewalLookups lookups;
    private final TradingIps ips;
    private final PushService push;
    private final EmailService email;
    private final Clock clock;

    public RenewalService(JdbcTemplate jdbc, AppUserRepository users, RenewalLookups lookups, TradingIps ips,
                          PushService push, EmailService email, Clock clock) {
        this.jdbc = jdbc; this.users = users; this.lookups = lookups; this.ips = ips; this.push = push; this.email = email;
        this.clock = clock;
    }

    private LocalDate today() { return LocalDate.now(clock.withZone(IST)); }

    // ---------------------------------------------------------------------------------------------- overview

    /** Everything on the page. The caller has checked the user is an admin. */
    public Overview overview() {
        LocalDate today = today();
        List<Upkeep> upkeep = new ArrayList<>(datedUpkeep(today));
        upkeep.add(tradingIps());
        upkeep.sort(Comparator.comparing((Upkeep u) -> u.daysLeft() == null ? Long.MAX_VALUE : u.daysLeft())
                .thenComparing(Upkeep::name));
        List<UserPlan> plans = plans(today);
        long expected = plans.stream().filter(p -> p.daysLeft() >= 0 && p.daysLeft() <= 30).mapToLong(UserPlan::pricePaise).sum();
        return new Overview(today, money(today), expected, plans, upkeep);
    }

    /** Paid users (not admins) with an end date, soonest first; "live" means live access and at least one LIVE strategy. */
    List<UserPlan> plans(LocalDate today) {
        Set<Long> liveUsers = new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT user_id FROM strategy_user_mode WHERE mode = 'LIVE'", Long.class));
        List<UserPlan> out = new ArrayList<>();
        for (AppUser u : users.findAll()) {
            if (u.isAdmin() || u.getPlan() == null || u.getPlan() == Plan.FREE || u.getPlanExpiresAt() == null
                    || u.getStatus() != AppUser.Status.ACTIVE) continue;
            LocalDate end = u.getPlanExpiresAt().atZone(IST).toLocalDate();
            out.add(new UserPlan(u.getId(), u.getUsername(), u.getFullName(), u.getPlan(), u.getPlan().label(),
                    u.isLiveAccess() && liveUsers.contains(u.getId()), u.getPlanExpiresAt(),
                    ChronoUnit.DAYS.between(today, end), u.getPlan().pricePerMonth() * 100L));
        }
        out.sort(Comparator.comparing(UserPlan::endsAt));
        return out;
    }

    /** Stored items, a Kite Connect card for each live-access user without one, the domains and the certificates. */
    List<Upkeep> datedUpkeep(LocalDate today) {
        List<Upkeep> out = new ArrayList<>();
        Map<Long, String> names = new HashMap<>();
        List<AppUser> all = users.findAll();
        all.forEach(u -> names.put(u.getId(), u.getUsername()));
        Set<Long> withKiteCard = new HashSet<>();
        jdbc.query("SELECT id, kind, name, detail, user_id, due_date, repeat_every, cost_paise, cost_period FROM app_renewal ORDER BY id", rs -> {
            Long userId = (Long) rs.getObject("user_id");
            if (userId != null && "KITE_APP".equals(rs.getString("kind"))) withKiteCard.add(userId);
            java.sql.Date d = rs.getDate("due_date");
            LocalDate due = d == null ? null : d.toLocalDate();
            Long left = due == null ? null : ChronoUnit.DAYS.between(today, due);
            boolean needsDate = due == null && !"CLOUD".equals(rs.getString("kind"));
            Long cost = (Long) rs.getObject("cost_paise");
            String status = due != null ? (left < 0 ? "Overdue" : left == 0 ? "Due today" : "Entered by hand")
                    : needsDate ? "Add date" : cost == null ? "Add cost" : "Entered by hand";
            out.add(new Upkeep("item-" + rs.getLong("id"), rs.getLong("id"), rs.getString("kind"), rs.getString("name"),
                    rs.getString("detail"), userId, due, left, "MANUAL", status, due == null ? !needsDate && cost != null : left > 7,
                    needsDate, cost, rs.getString("cost_period"), rs.getString("repeat_every")));
        });
        for (AppUser u : all) {
            if (!u.isLiveAccess() || withKiteCard.contains(u.getId())) continue;
            out.add(new Upkeep("kite-user-" + u.getId(), null, "KITE_APP", "Kite Connect app: " + u.getUsername(),
                    "Zerodha developer app (monthly subscription) used for " + u.getUsername() + "'s live orders",
                    u.getId(), null, null, "MANUAL", "Add date", false, true, null, "MONTH", "MONTHLY"));
        }
        for (String domain : lookups.domains()) {
            RenewalLookups.Lookup l = lookups.domain(domain);
            Long left = l.expires() == null ? null : ChronoUnit.DAYS.between(today, l.expires());
            out.add(new Upkeep("domain-" + domain, null, "DOMAIN", domain, "Domain registration (looked up from the registry daily)",
                    null, l.expires(), left, "RDAP", l.expires() == null ? "Lookup failed: " + l.error() : "Automatic",
                    left != null && left > 7, false, null, "YEAR", "YEARLY"));
        }
        for (String host : lookups.certHosts()) {
            RenewalLookups.Lookup l = lookups.cert(host);
            Long left = l.expires() == null ? null : ChronoUnit.DAYS.between(today, l.expires());
            out.add(new Upkeep("cert-" + host, null, "CERT", "HTTPS certificate", host + " (renews itself about 30 days before it ends)",
                    null, l.expires(), left, "TLS", l.expires() == null ? "Lookup failed: " + l.error() : "Automatic",
                    left != null && left > 7, false, null, null, "NONE"));
        }
        return out;
    }

    /** The trading IP groups: static IPs never expire, so the card only shows whether every proxy answers. */
    private Upkeep tradingIps() {
        try {
            TradingIps.Overview o = ips.overview();
            List<TradingIps.GroupView> proxied = o.groups().stream().filter(g -> g.proxy() != null).toList();
            long down = proxied.stream().filter(g -> Boolean.FALSE.equals(g.up())).count();
            String list = String.join(", ", o.groups().stream().map(g -> g.name() + " " + g.publicIp()).toList());
            return new Upkeep("trading-ips", null, "IPS", "Trading IPs", list.isEmpty() ? "No groups set up" : list, null,
                    null, null, "HEALTH", down == 0 ? "All up" : down + " of " + proxied.size() + " down", down == 0,
                    false, null, null, "NONE");
        } catch (RuntimeException e) {
            return new Upkeep("trading-ips", null, "IPS", "Trading IPs", "Health not available: " + e.getMessage(), null,
                    null, null, "HEALTH", "Unknown", false, false, null, null, "NONE");
        }
    }

    /** Paid orders per month (the last 6, this one included) against running costs at today's rates (yearly ones / 12). */
    Money money(LocalDate today) {
        YearMonth now = YearMonth.from(today);
        YearMonth first = now.minusMonths(5);
        Map<YearMonth, Long> earned = new TreeMap<>();
        jdbc.query("SELECT paid_at, amount_paise FROM payment_order WHERE status = 'PAID' AND paid_at >= ?", rs -> {
            YearMonth m = YearMonth.from(rs.getTimestamp("paid_at").toInstant().atZone(IST));
            earned.merge(m, rs.getLong("amount_paise"), Long::sum);
        }, Timestamp.from(first.atDay(1).atStartOfDay(IST).toInstant()));
        long costs = monthlyCosts();
        List<Month> months = new ArrayList<>();
        for (YearMonth m = first; !m.isAfter(now); m = m.plusMonths(1))
            months.add(new Month(m.toString(), earned.getOrDefault(m, 0L), costs));
        long thisMonth = earned.getOrDefault(now, 0L);
        return new Money(thisMonth, earned.getOrDefault(now.minusMonths(1), 0L), costs, thisMonth - costs, months);
    }

    long monthlyCosts() {
        Long sum = jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN cost_period = 'YEAR' THEN cost_paise / 12 ELSE cost_paise END), 0) "
                + "FROM app_renewal WHERE cost_paise IS NOT NULL", Long.class);
        return sum == null ? 0 : sum;
    }

    // ---------------------------------------------------------------------------------------------- items

    @Transactional
    public long create(ItemRequest r) {
        ItemRequest v = validate(r);
        Instant now = Instant.now(clock);
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(c -> {
            var ps = c.prepareStatement("INSERT INTO app_renewal (kind, name, detail, user_id, due_date, repeat_every, cost_paise, "
                    + "cost_period, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", new String[]{"id"});
            bind(ps, v);
            ps.setTimestamp(9, Timestamp.from(now));
            ps.setTimestamp(10, Timestamp.from(now));
            return ps;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    @Transactional
    public void update(long id, ItemRequest r) {
        ItemRequest v = validate(r);
        int n = jdbc.update(c -> {
            var ps = c.prepareStatement("UPDATE app_renewal SET kind = ?, name = ?, detail = ?, user_id = ?, due_date = ?, "
                    + "repeat_every = ?, cost_paise = ?, cost_period = ?, updated_at = ? WHERE id = ?");
            bind(ps, v);
            ps.setTimestamp(9, Timestamp.from(Instant.now(clock)));
            ps.setLong(10, id);
            return ps;
        });
        if (n == 0) throw notFound(id);
    }

    /** Marks a repeating item renewed: its due date moves on a month or a year. Returns the new date. */
    @Transactional
    public LocalDate renewed(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT due_date, repeat_every FROM app_renewal WHERE id = ?", id);
        if (rows.isEmpty()) throw notFound(id);
        Object d = rows.get(0).get("due_date");
        String repeat = (String) rows.get(0).get("repeat_every");
        if (d == null) throw new TradingException("Set a due date first");
        LocalDate due = d instanceof java.sql.Date sd ? sd.toLocalDate() : LocalDate.parse(d.toString());
        LocalDate next = switch (repeat) {
            case "MONTHLY" -> due.plusMonths(1);
            case "YEARLY" -> due.plusYears(1);
            default -> throw new TradingException("This item doesn't repeat: edit its date instead");
        };
        jdbc.update("UPDATE app_renewal SET due_date = ?, updated_at = ? WHERE id = ?", java.sql.Date.valueOf(next),
                Timestamp.from(Instant.now(clock)), id);
        return next;
    }

    @Transactional
    public void delete(long id) {
        if (jdbc.update("DELETE FROM app_renewal WHERE id = ?", id) == 0) throw notFound(id);
    }

    private ItemRequest validate(ItemRequest r) {
        if (r == null || r.name() == null || r.name().isBlank()) throw new TradingException("Give the item a name");
        String kind = r.kind() == null ? "OTHER" : r.kind().trim().toUpperCase(Locale.ROOT);
        String repeat = r.repeat() == null ? "NONE" : r.repeat().trim().toUpperCase(Locale.ROOT);
        String period = r.costPeriod() == null ? "MONTH" : r.costPeriod().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) throw new TradingException("Kind must be one of " + new TreeSet<>(KINDS));
        if (!REPEATS.contains(repeat)) throw new TradingException("Repeat must be NONE, MONTHLY or YEARLY");
        if (!PERIODS.contains(period)) throw new TradingException("Cost period must be MONTH or YEAR");
        if (r.costPaise() != null && r.costPaise() < 0) throw new TradingException("Cost cannot be negative");
        if (r.name().length() > 120) throw new TradingException("Name is too long (120 characters at most)");
        if (r.detail() != null && r.detail().length() > 500) throw new TradingException("Details are too long (500 characters at most)");
        if (r.userId() != null && users.findById(r.userId()).isEmpty()) throw new TradingException("No user " + r.userId());
        String detail = r.detail() == null || r.detail().isBlank() ? null : r.detail().trim();
        return new ItemRequest(kind, r.name().trim(), detail, r.userId(), r.dueDate(), repeat, r.costPaise(), period);
    }

    private static void bind(java.sql.PreparedStatement ps, ItemRequest v) throws java.sql.SQLException {
        ps.setString(1, v.kind());
        ps.setString(2, v.name());
        ps.setString(3, v.detail());
        ps.setObject(4, v.userId());
        ps.setObject(5, v.dueDate() == null ? null : java.sql.Date.valueOf(v.dueDate()));
        ps.setString(6, v.repeat());
        ps.setObject(7, v.costPaise());
        ps.setString(8, v.costPeriod());
    }

    private static TradingException notFound(long id) {
        return new TradingException(HttpStatus.NOT_FOUND, "No renewal item " + id);
    }

    // ---------------------------------------------------------------------------------------------- alerts

    /**
     * Alerts the admins about every dated item that has reached a reminder step (30/7/1/0 days; 7/1/0 for automatic
     * renewals) and hasn't been alerted for that step. A step missed (the server was down that day) is still sent the
     * next day. Returns how many items were alerted.
     */
    @Transactional
    public int sendAlerts() {
        LocalDate today = today();
        int n = 0;
        for (Upkeep u : datedUpkeep(today)) {
            if (u.dueDate() == null || u.daysLeft() == null) continue;
            List<Integer> steps = "MANUAL".equals(u.source()) ? MANUAL_STEPS : AUTO_STEPS;
            Integer step = step(u.daysLeft(), steps);
            if (step == null) continue;
            try {
                jdbc.update("INSERT INTO app_renewal_alert (item_key, due_date, days_before, sent_at) VALUES (?, ?, ?, ?)",
                        u.key(), java.sql.Date.valueOf(u.dueDate()), step, Timestamp.from(Instant.now(clock)));
            } catch (DuplicateKeyException already) {
                continue;
            }
            alert(u);
            n++;
        }
        return n;
    }

    /** The reminder step this many days before the due date falls in, or null before the first step. */
    static Integer step(long daysLeft, List<Integer> steps) {
        if (daysLeft <= 0) return 0;
        Integer hit = null;
        for (int s : steps) if (s >= daysLeft && (hit == null || s < hit)) hit = s;
        return hit;
    }

    private void alert(Upkeep u) {
        long left = u.daysLeft();
        String date = DateTimeFormatter.ofPattern("d MMM").format(u.dueDate());
        String when = left < 0 ? "overdue since " + date : left == 0 ? "due today" : "due in " + left + (left == 1 ? " day" : " days") + " (" + date + ")";
        log.warn("RENEWAL_DUE {} {} days={}", u.key(), u.dueDate(), left);
        PushService.Alert a = new PushService.Alert((left <= 1 ? "⚠️ " : "") + "Renewal " + when, u.name() + " is " + when + ".",
                "/renewals", "renewal-" + u.key(), 24 * 3600);
        for (AppUser admin : users.findAll()) {
            if (!admin.isAdmin() || admin.getStatus() != AppUser.Status.ACTIVE) continue;
            try {
                push.notify(admin.getId(), a);
            } catch (RuntimeException e) {
                log.warn("RENEWAL alert to admin {} not sent: {}", admin.getId(), e.getMessage());
            }
        }
        try {
            email.renewalDue(u.name(), u.detail(), u.dueDate(), left);
        } catch (RuntimeException e) {
            log.warn("RENEWAL email for {} not queued: {}", u.key(), e.getMessage());
        }
    }

    @Scheduled(cron = "${renewals.alert-cron:0 30 9 * * *}", zone = "Asia/Kolkata")
    public void dailyAlerts() {
        try {
            int n = sendAlerts();
            if (n > 0) log.info("RENEWAL alerts sent: {}", n);
        } catch (RuntimeException e) {
            log.error("RENEWAL alerts failed: {}", e.getMessage(), e);
        }
    }
}
