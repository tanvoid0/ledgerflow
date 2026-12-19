package io.ledgerflow.gateway.application;

import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The injection guard for the ledger assistant: a fixed set of read-only query tools, each a GET to one
 * of the gateway's own public read endpoints with only whitelisted, sanitised params. The LLM chooses a
 * tool name and params; it never sees or emits a URL or SQL, and an unknown tool or param reaches nothing.
 */
@Component
public class QueryCatalog {

    private static final Set<String> ORDER_STATUSES =
            Set.of("HELD", "PENDING_PAYMENT", "CONFIRMED", "CANCELLED", "REFUNDED", "EXPIRED", "FAILED");

    private static final Set<String> ENRICHMENT_KINDS = Set.of("payment", "refund");

    /** refund_total's periods, a List so the prompt shows them in a stable order; every window is UTC and [from, to). */
    static final List<String> PERIODS = List.of("today", "yesterday", "last_7_days", "last_30_days", "this_month", "last_month");

    /** name -> what the LLM is told it does; the description doubles as the prompt's tool list. */
    public static final Map<String, String> TOOLS = Map.of(
            "review_cases", "fraud cases flagged REVIEW or BLOCK, newest 50. No params.",
            "orders_by_status", "ticket orders filtered by status. params: status (one of " + ORDER_STATUSES + "), limit (1-200).",
            "recent_payments", "the newest payments with amount and state. params: limit (1-200).",
            "category_breakdown", "settled payments or refunds grouped by LLM-derived category and currency, each with a count and "
                    + "total amount; totals are per currency, never added across currencies. "
                    + "Use for 'break refunds down by category/reason'. params: kind (one of " + ENRICHMENT_KINDS + "; omit for both).",
            "refund_total", "how much was refunded in a time window: one row per currency with a count and total amount; "
                    + "totals are per currency, never added across currencies. Use for 'how much did we refund today/last week/last month'. "
                    + "params: period (required, one of " + PERIODS + "). 'last week' or 'past 7 days' means last_7_days, "
                    + "'past month' or 'last 30 days' means last_30_days, 'last month' means the previous calendar month (last_month). "
                    + "Windows are UTC.");

    private final RestClient api;
    private final Clock clock;

    QueryCatalog(RestClient ledgerApi) {
        this.api = ledgerApi;
        this.clock = Clock.systemUTC();
    }

    public boolean has(String tool) {
        return tool != null && TOOLS.containsKey(tool);
    }

    /** Runs the tool and returns the raw JSON rows for the LLM to phrase. The bearer is the caller's own token. */
    public String run(String tool, Map<String, String> params, String bearer) {
        var uri = uri(tool, params == null ? Map.of() : params, clock.instant());
        return api.get().uri(uri).header(HttpHeaders.AUTHORIZATION, bearer).retrieve().body(String.class);
    }

    /** The same guard against the system clock, for callers that don't pin a time. */
    static URI uri(String tool, Map<String, String> params) {
        return uri(tool, params, Instant.now());
    }

    /**
     * Pure, so the whitelisting is unit-testable without a server: unknown params dropped, status/kind/period
     * validated, limit clamped. {@code now} is passed in so a period's window is deterministic under test.
     */
    static URI uri(String tool, Map<String, String> params, Instant now) {
        return switch (tool) {
            case "review_cases" -> URI.create("/api/v1/cases");
            case "recent_payments" -> UriComponentsBuilder.fromPath("/api/v1/payments")
                    .queryParam("limit", limit(params)).build().toUri();
            case "orders_by_status" -> {
                var b = UriComponentsBuilder.fromPath("/api/v1/orders/all").queryParam("limit", limit(params));
                status(params).ifPresent(s -> b.queryParam("status", s));
                yield b.build().toUri();
            }
            case "category_breakdown" -> {
                var b = UriComponentsBuilder.fromPath("/api/v1/payments/breakdown");
                kind(params).ifPresent(k -> b.queryParam("kind", k));
                yield b.build().toUri();
            }
            case "refund_total" -> {
                var w = window(params, now);
                yield UriComponentsBuilder.fromPath("/api/v1/payments/totals").queryParam("kind", "refund")
                        .queryParam("from", w.from().toString()).queryParam("to", w.to().toString()).build().toUri();
            }
            default -> throw new IllegalArgumentException("unknown tool: " + tool);
        };
    }

    private static int limit(Map<String, String> params) {
        try {
            return Math.clamp(Long.parseLong(params.getOrDefault("limit", "50")), 1, 200);
        } catch (NumberFormatException e) {
            return 50;
        }
    }

    private static Optional<String> status(Map<String, String> params) {
        var s = params.get("status");
        if (s == null) return Optional.empty();
        var up = s.strip().toUpperCase();
        if (!ORDER_STATUSES.contains(up)) throw new IllegalArgumentException("unknown order status: " + s);
        return Optional.of(up);
    }

    private static Optional<String> kind(Map<String, String> params) {
        var k = params.get("kind");
        if (k == null) return Optional.empty();
        var low = k.strip().toLowerCase();
        if (!ENRICHMENT_KINDS.contains(low)) throw new IllegalArgumentException("unknown enrichment kind: " + k);
        return Optional.of(low);
    }

    private record Window(Instant from, Instant to) {}

    /** Turns a whitelisted period into a UTC [from, to); a missing or unknown period is rejected, never guessed. */
    private static Window window(Map<String, String> params, Instant now) {
        var p = params.get("period");
        if (p == null) throw new IllegalArgumentException("missing period");
        var today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        var startOfToday = today.atStartOfDay().toInstant(ZoneOffset.UTC);
        var firstOfMonth = today.withDayOfMonth(1);
        var startOfMonth = firstOfMonth.atStartOfDay().toInstant(ZoneOffset.UTC);
        return switch (p.strip().toLowerCase(Locale.ROOT)) {
            case "today" -> new Window(startOfToday, now);
            case "yesterday" -> new Window(startOfToday.minus(1, ChronoUnit.DAYS), startOfToday);
            case "last_7_days" -> new Window(now.minus(7, ChronoUnit.DAYS), now);
            case "last_30_days" -> new Window(now.minus(30, ChronoUnit.DAYS), now);
            case "this_month" -> new Window(startOfMonth, now);
            case "last_month" -> new Window(firstOfMonth.minusMonths(1).atStartOfDay().toInstant(ZoneOffset.UTC), startOfMonth);
            default -> throw new IllegalArgumentException("unknown period: " + p);
        };
    }
}
