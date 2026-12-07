package com.tradeanalysis.marketdata.client;

import com.tradeanalysis.common.exception.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads the Kite instruments CSVs once on first lookup and caches symbol → instrument_token.
 * NSE: EQ + INDICES. NFO: the monthly index futures, served as the synthetic symbols {@code NIFTY FUT} and
 * {@code BANKNIFTY FUT} (indices carry no volume; their futures do). Call refresh() to re-download.
 */
@Component
public class KiteInstrumentCache {

    private static final Logger log = LoggerFactory.getLogger(KiteInstrumentCache.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    /** Synthetic futures symbol → underlying as Kite spells it in tradingsymbols (NIFTY26DECFUT, BANKNIFTY26DECFUT). */
    static final Map<String, String> FUTURES = Map.of(
            "NIFTY FUT", "NIFTY",
            "NIFTY 50 FUT", "NIFTY",
            "BANKNIFTY FUT", "BANKNIFTY",
            "NIFTY BANK FUT", "BANKNIFTY");

    /** NIFTY26DECFUT → NIFTY. Excludes FINNIFTY, MIDCPNIFTY etc. only by the underlyings asked for. */
    private static final Pattern FUT_SYMBOL = Pattern.compile("^([A-Z]+)\\d{2}[A-Z]{3}FUT$");

    record FutContract(String tradingsymbol, long token, LocalDate expiry) {}

    private final RestClient http;
    private final KiteCredentials credentials;

    public KiteInstrumentCache(KiteCredentials credentials) {
        this.credentials = credentials;
        this.http = RestClient.builder()
                .baseUrl("https://api.kite.trade")
                .defaultHeader("X-Kite-Version", "3")
                .build();
    }

    // tradingsymbol (uppercase) → instrument_token
    private final Map<String, Long> cache = new ConcurrentHashMap<>();
    // underlying (NIFTY, BANKNIFTY) → its listed futures contracts
    private final Map<String, List<FutContract>> futures = new ConcurrentHashMap<>();

    /** Whether {@code symbol} is one of the synthetic index-futures symbols. */
    public static boolean isFuture(String symbol) {
        return FUTURES.containsKey(symbol.toUpperCase());
    }

    public long tokenFor(String symbol) {
        String sym = symbol.toUpperCase();
        if (isFuture(sym)) return frontMonthFor(sym, LocalDate.now(IST)).token();
        if (cache.isEmpty()) refresh();
        Long token = cache.get(sym);
        if (token == null) throw new NotFoundException("No instrument token found for symbol: " + symbol);
        return token;
    }

    /** The contract a futures symbol means on {@code day}: the nearest expiry on or after it. */
    FutContract frontMonthFor(String symbol, LocalDate day) {
        String underlying = FUTURES.get(symbol.toUpperCase());
        Optional<FutContract> c = frontMonth(futures.getOrDefault(underlying, List.of()), day);
        if (c.isEmpty()) {          // first use, or the list has run out of unexpired contracts: download again once
            refreshFutures();
            c = frontMonth(futures.getOrDefault(underlying, List.of()), day);
        }
        FutContract contract = c.orElseThrow(() -> new NotFoundException("No unexpired futures contract for: " + symbol));
        log.debug("{} on {} → {} (token {}, expiry {})", symbol, day, contract.tradingsymbol(), contract.token(), contract.expiry());
        return contract;
    }

    static Optional<FutContract> frontMonth(List<FutContract> contracts, LocalDate day) {
        return contracts.stream()
                .filter(c -> !c.expiry().isBefore(day))
                .min(Comparator.comparing(FutContract::expiry));
    }

    public void refresh() {
        try {
            String csv = download("/instruments/NSE");
            if (csv == null || csv.isBlank()) return;

            Map<String, Long> fresh = new ConcurrentHashMap<>();
            try (BufferedReader reader = new BufferedReader(new StringReader(csv))) {
                String header = reader.readLine(); // skip header
                if (header == null) return;

                // Columns: instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,
                //          strike,tick_size,lot_size,instrument_type,segment,exchange
                // Note: segment for equities = "NSE", for indices = "NSE-INDICES"
                // Filter on exchange (col 11) = "NSE" to capture both EQ and INDICES
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] cols = line.split(",", -1);
                    if (cols.length < 12) continue;
                    String instrType = cols[9].trim();
                    String exchange  = cols[11].trim();
                    if (!"NSE".equals(exchange)) continue;
                    if (!"EQ".equals(instrType) && !"INDICES".equals(instrType)) continue;
                    try {
                        long token = Long.parseLong(cols[0].trim());
                        String sym = cols[2].trim().toUpperCase();
                        fresh.put(sym, token);
                    } catch (NumberFormatException ignored) {}
                }
            }
            cache.clear();
            cache.putAll(fresh);
            log.info("Instrument cache loaded: {} symbols", cache.size());
        } catch (Exception e) {
            log.error("Failed to refresh instrument cache: {}", e.getMessage(), e);
        }
        refreshFutures();
    }

    /** Downloads the NFO list and keeps the futures of the underlyings in {@link #FUTURES}. */
    void refreshFutures() {
        try {
            String csv = download("/instruments/NFO");
            if (csv == null || csv.isBlank()) return;
            Map<String, List<FutContract>> fresh = parseFutures(csv, new HashSet<>(FUTURES.values()));
            if (fresh.isEmpty()) {
                log.warn("NFO instrument list had no futures for {}", new HashSet<>(FUTURES.values()));
                return;
            }
            futures.clear();
            futures.putAll(fresh);
            fresh.forEach((u, list) -> log.info("Futures loaded for {}: {}", u,
                    list.stream().map(c -> c.tradingsymbol() + "@" + c.expiry()).toList()));
        } catch (Exception e) {
            log.error("Failed to refresh futures instruments: {}", e.getMessage(), e);
        }
    }

    /** NFO CSV → underlying → its FUT contracts, for the given underlyings only. */
    static Map<String, List<FutContract>> parseFutures(String csv, Set<String> underlyings) throws IOException {
        Map<String, List<FutContract>> out = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new StringReader(csv))) {
            if (reader.readLine() == null) return out;   // header
            String line;
            while ((line = reader.readLine()) != null) {
                String[] cols = line.split(",", -1);
                if (cols.length < 12) continue;
                if (!"FUT".equals(cols[9].trim()) || !"NFO-FUT".equals(cols[10].trim())) continue;
                String ts = cols[2].trim().toUpperCase();
                Matcher m = FUT_SYMBOL.matcher(ts);
                if (!m.matches() || !underlyings.contains(m.group(1))) continue;
                try {
                    out.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(
                            new FutContract(ts, Long.parseLong(cols[0].trim()), LocalDate.parse(cols[5].trim())));
                } catch (NumberFormatException | DateTimeParseException ignored) {}
            }
        }
        out.values().forEach(l -> l.sort(Comparator.comparing(FutContract::expiry)));
        return out;
    }

    private String download(String path) {
        return http.get()
                .uri(path)
                .header("Authorization", credentials.authHeader())
                .retrieve()
                .body(String.class);
    }
}
