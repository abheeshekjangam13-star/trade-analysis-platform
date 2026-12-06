package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.compliance.ComplianceAudit;
import com.tradeanalysis.strategy.notify.EmailService;
import com.tradeanalysis.strategy.user.AppUser;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * ADMIN: emails picked users that live trading is open. Each email carries the user's own trading IP when they are in a
 * configured IP group other than "default" (this server's IP isn't a dedicated one); otherwise it tells them to email
 * the admin for one. Only ACTIVE users with an email address; the rest come back in {@code skipped} with the reason.
 */
@Service
public class LiveTradingAnnouncement {

    public record Result(List<String> sent, List<String> skipped) {}

    /**
     * LIVE_TRADING: live trading is open (setup steps, new address). UPGRADE: upgrade to Premium on sysgrow.in first.
     * SITE_MOVED: the old site is retired, use the new address.
     */
    public enum Template { LIVE_TRADING, UPGRADE, SITE_MOVED }

    private final AppUserRepository users;
    private final EmailService emails;
    private final EgressGroups egress;
    private final TradingService trading;
    private final ComplianceAudit audit;

    public LiveTradingAnnouncement(AppUserRepository users, EmailService emails, EgressGroups egress, TradingService trading,
                                   ComplianceAudit audit) {
        this.users = users; this.emails = emails; this.egress = egress; this.trading = trading; this.audit = audit;
    }

    @Transactional
    public Result send(Collection<Long> userIds, String note) { return send(userIds, note, Template.LIVE_TRADING); }

    @Transactional
    public Result send(Collection<Long> userIds, String note, Template template) {
        Template tpl = template == null ? Template.LIVE_TRADING : template;
        trading.requireAdmin("send announcement emails");
        if (userIds == null || userIds.isEmpty()) throw new TradingException("Pick at least one user");
        String n = note == null || note.isBlank() ? null : note.trim();
        if (n != null && n.length() > 1000) throw new TradingException("Keep the note under 1000 characters");
        List<String> sent = new ArrayList<>(), skipped = new ArrayList<>();
        for (Long id : new LinkedHashSet<>(userIds)) {
            AppUser u = users.findById(id).orElse(null);
            if (u == null) { skipped.add("#" + id + ": no such user"); continue; }
            if (u.getStatus() != AppUser.Status.ACTIVE) { skipped.add(u.getUsername() + ": not active (" + u.getStatus() + ")"); continue; }
            if (u.getEmail() == null || u.getEmail().isBlank()) { skipped.add(u.getUsername() + ": no email address"); continue; }
            if (tpl == Template.SITE_MOVED) {
                emails.siteMoved(u, n);
            } else if (tpl == Template.UPGRADE) {
                var plan = u.effectivePlan(java.time.Instant.now());
                if (plan.liveTrading()) { skipped.add(u.getUsername() + ": already on " + plan + " (send the live trading email)"); continue; }
                emails.premiumUpgradeOpen(u, n);
            } else {
                emails.liveTradingOpen(u, tradingIp(u), n);
            }
            sent.add(u.getUsername());
        }
        if (!sent.isEmpty())
            audit.record(switch (tpl) { case UPGRADE -> "PREMIUM_UPGRADE_EMAIL"; case SITE_MOVED -> "SITE_MOVED_EMAIL"; default -> "LIVE_TRADING_EMAIL"; },
                    "sent to " + (sent.size() > 50 ? sent.size() + " users" : String.join(", ", sent)));
        return new Result(sent, skipped);
    }

    /** The user's dedicated trading IP, or null when they have none yet (default group, or a group not set up here). */
    String tradingIp(AppUser u) {
        String group = EgressGroups.nameOf(u.getEgressGroup());
        if (EgressGroups.DEFAULT.equals(group)) return null;
        return egress.find(group).map(EgressGroups.Group::publicIp).orElse(null);
    }
}
