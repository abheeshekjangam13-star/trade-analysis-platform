package com.tradeanalysis.strategy.trading;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Outbound IP groups for users' own broker calls. Zerodha (and Angel One) accept API orders only from the static IP
 * registered on the user's app, and one static IP may be shared only within a family. So each family trading live is
 * an IP group: {@link #DEFAULT} is this server's own IP; every other group sends its users' broker calls through its
 * own proxy VM (an HTTPS CONNECT tunnel: the proxy sees only encrypted traffic, never keys or tokens), so they reach the
 * broker from that VM's static IP.
 *
 * <p>Configured with {@code EGRESS_GROUPS=B=10.160.0.10:8888@34.1.2.3,C=10.160.0.11:8888@34.5.6.7} (name = proxy
 * host:port @ the proxy VM's public IP) and {@code EGRESS_DEFAULT_PUBLIC_IP} (this server's public IP, shown to users and
 * sent to Angel One). A user's group is app_user.egress_group (null = default).
 *
 * <p>There is never a fallback: a user whose group is not configured gets no broker client at all, rather than calls
 * from another family's IP.
 */
@Component
public class EgressGroups {

    public static final String DEFAULT = "default";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern ENTRY = Pattern.compile("([A-Za-z0-9_-]{1,32})=([A-Za-z0-9.-]+):(\\d{1,5})@([0-9.]+)");

    /** One IP group; proxyHost null = direct (this server's own IP). */
    public record Group(String name, String proxyHost, int proxyPort, String publicIp) {
        public boolean direct() { return proxyHost == null; }
    }

    private final Map<String, Group> groups;

    public EgressGroups(@Value("${egress.groups:}") String spec,
                        @Value("${egress.default-public-ip:}") String defaultPublicIp) {
        Map<String, Group> g = new LinkedHashMap<>();
        g.put(DEFAULT, new Group(DEFAULT, null, 0, blankToNull(defaultPublicIp)));
        for (String part : (spec == null ? "" : spec).split(",")) {
            String p = part.strip();
            if (p.isEmpty()) continue;
            Matcher m = ENTRY.matcher(p);
            if (!m.matches())
                throw new IllegalArgumentException("egress.groups: '" + p + "' is not name=host:port@publicIp");
            String name = m.group(1);
            if (name.equalsIgnoreCase(DEFAULT) || g.containsKey(name))
                throw new IllegalArgumentException("egress.groups: group '" + name + "' is reserved or listed twice");
            int port = Integer.parseInt(m.group(3));
            if (port < 1 || port > 65535) throw new IllegalArgumentException("egress.groups: bad port in '" + p + "'");
            g.put(name, new Group(name, m.group(2), port, m.group(4)));
        }
        this.groups = Collections.unmodifiableMap(g);
    }

    /** The user's group name, normalised: null/blank = default. */
    public static String nameOf(String egressGroup) {
        return egressGroup == null || egressGroup.isBlank() ? DEFAULT : egressGroup.strip();
    }

    public static boolean validName(String name) { return name != null && NAME.matcher(name).matches(); }

    /** Why a user in a group that this server doesn't have gets no broker client. */
    public static String notConfigured(String group) {
        return "Your trading IP group " + group + " isn't set up on this server: ask the admin";
    }

    /** The configured group with this name (null/blank = default), or empty if it is not configured here. */
    public Optional<Group> find(String egressGroup) { return Optional.ofNullable(groups.get(nameOf(egressGroup))); }

    /** Every configured group, default first. */
    public Collection<Group> all() { return groups.values(); }

    /**
     * A copy of the builder whose requests leave through this group: unchanged for the default group, else through
     * the group's proxy (HTTPS CONNECT).
     */
    public RestClient.Builder builder(Group g, RestClient.Builder base) {
        if (g.direct()) return base.clone();
        HttpClient client = HttpClient.newBuilder()
                .proxy(ProxySelector.of(new InetSocketAddress(g.proxyHost(), g.proxyPort())))
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(20));
        return base.clone().requestFactory(factory);
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }
}
