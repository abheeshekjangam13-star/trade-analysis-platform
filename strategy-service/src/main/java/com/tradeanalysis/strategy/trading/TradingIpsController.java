package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.compliance.ComplianceAudit;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/trading")
@Tag(name = "Trading IPs", description = "Outbound IP groups for users' broker orders (one static IP per family)")
public class TradingIpsController {

    public record GroupRequest(String group) {}

    private final TradingIps ips;
    private final ComplianceAudit audit;
    private final LiveTradingAnnouncement announcement;

    public TradingIpsController(TradingIps ips, ComplianceAudit audit, LiveTradingAnnouncement announcement) {
        this.ips = ips; this.audit = audit; this.announcement = announcement;
    }

    @GetMapping("/ips")
    @Operation(summary = "Trading IP groups: each group's public IP, proxy health (checked now) and users (ADMIN)")
    public TradingIps.Overview overview() { return ips.overview(); }

    @PutMapping("/live-access/users/{userId}/egress-group")
    @Operation(summary = "Move a user to a trading IP group (ADMIN; refused while they have LIVE strategies or open live positions)")
    public TradingIps.Overview setUserGroup(@PathVariable Long userId, @RequestBody GroupRequest r) {
        if (r == null || r.group() == null) throw new TradingException("Missing group (\"default\" for this server's own IP)");
        TradingIps.Overview o = ips.setUserGroup(userId, r.group());
        audit.record("EGRESS_GROUP_SET", "user " + userId + " group " + EgressGroups.nameOf(r.group()));
        return o;
    }

    public record AnnouncementRequest(java.util.List<Long> userIds, String note, LiveTradingAnnouncement.Template template) {}

    @PostMapping("/live-announcement")
    @Operation(summary = "ADMIN: email picked users that live trading is open (template LIVE_TRADING, the default) or that they can upgrade to Premium on sysgrow.in first (UPGRADE)")
    public LiveTradingAnnouncement.Result announce(@RequestBody AnnouncementRequest r) {
        if (r == null) throw new TradingException("Pick at least one user");
        return announcement.send(r.userIds(), r.note(), r.template());
    }

    @GetMapping("/my-ip")
    @Operation(summary = "Your trading IP group and the IP to register on your own Kite / Angel One app")
    public TradingIps.MyIp mine() { return ips.mine(); }
}
