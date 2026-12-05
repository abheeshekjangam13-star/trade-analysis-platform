package com.tradeanalysis.strategy.renewal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Expiry dates the application looks up itself: each domain's registration (from the registry's RDAP record, via
 * rdap.org) and each host's HTTPS certificate. Answers are kept for a day; a failed lookup is retried after an hour.
 */
@Component
public class RenewalLookups {

    private static final Logger log = LoggerFactory.getLogger(RenewalLookups.class);
    private static final Duration KEEP = Duration.ofDays(1), RETRY = Duration.ofHours(1), TIMEOUT = Duration.ofSeconds(6);

    /** A looked-up expiry date, or the reason there isn't one. */
    public record Lookup(LocalDate expires, String error, Instant checkedAt) {}

    private final List<String> domains;
    private final List<String> certHosts;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Map<String, Lookup> cache = new ConcurrentHashMap<>();

    public RenewalLookups(@Value("${renewals.domains:}") String domains,
                          @Value("${renewals.cert-hosts:}") String certHosts,
                          @Value("${notifications.app-url:}") String appUrl, ObjectMapper json) {
        this.domains = split(domains);
        List<String> hosts = split(certHosts);
        if (hosts.isEmpty() && !"-".equals(certHosts.trim())) {
            try {
                URI u = URI.create(appUrl);
                if ("https".equals(u.getScheme()) && u.getHost() != null) hosts = List.of(u.getHost());
            } catch (IllegalArgumentException ignored) { }
        }
        this.certHosts = "-".equals(certHosts.trim()) ? List.of() : hosts;
        this.json = json;
    }

    public List<String> domains()   { return domains; }
    public List<String> certHosts() { return certHosts; }

    public Lookup domain(String domain) { return cached("domain:" + domain, () -> rdap(domain)); }
    public Lookup cert(String host)     { return cached("cert:" + host, () -> tls(host)); }

    private Lookup cached(String key, java.util.function.Supplier<Lookup> fetch) {
        Lookup l = cache.get(key);
        Instant now = Instant.now();
        if (l != null && l.checkedAt().plus(l.error() == null ? KEEP : RETRY).isAfter(now)) return l;
        l = fetch.get();
        cache.put(key, l);
        return l;
    }

    private Lookup rdap(String domain) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://rdap.org/domain/" + domain)).timeout(TIMEOUT)
                    .header("Accept", "application/rdap+json, application/json").GET().build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return failed("domain " + domain, "registry answered HTTP " + r.statusCode());
            LocalDate d = expiration(json.readTree(r.body()));
            return d == null ? failed("domain " + domain, "no expiration in the registry record")
                    : new Lookup(d, null, Instant.now());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return failed("domain " + domain, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
    }

    /** The "expiration" event of an RDAP domain record, as an IST date. */
    static LocalDate expiration(JsonNode rdap) {
        for (JsonNode ev : rdap.path("events"))
            if ("expiration".equalsIgnoreCase(ev.path("eventAction").asText()))
                return OffsetDateTime.parse(ev.path("eventDate").asText()).atZoneSameInstant(RenewalService.IST).toLocalDate();
        return null;
    }

    private Lookup tls(String host) {
        try (SSLSocket s = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
            s.connect(new InetSocketAddress(host, 443), (int) TIMEOUT.toMillis());
            s.setSoTimeout((int) TIMEOUT.toMillis());
            javax.net.ssl.SSLParameters p = s.getSSLParameters();
            p.setServerNames(List.of(new javax.net.ssl.SNIHostName(host)));
            s.setSSLParameters(p);
            s.startHandshake();
            X509Certificate c = (X509Certificate) s.getSession().getPeerCertificates()[0];
            return new Lookup(c.getNotAfter().toInstant().atZone(RenewalService.IST).toLocalDate(), null, Instant.now());
        } catch (Exception e) {
            return failed("certificate " + host, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
    }

    private static Lookup failed(String what, String error) {
        log.warn("RENEWAL lookup of {} failed: {}", what, error);
        return new Lookup(null, error, Instant.now());
    }

    private static List<String> split(String s) {
        return s == null ? List.of() : Arrays.stream(s.split(",")).map(String::trim)
                .filter(x -> !x.isEmpty() && !"-".equals(x)).toList();
    }
}
