package io.ledgerflow.gateway.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The injection guard: only whitelisted tools and params ever shape the outbound URL. */
class QueryCatalogTest {

    @Test
    void unknownTool_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> QueryCatalog.uri("drop_table", Map.of()));
    }

    @Test
    void reviewCases_takesNoParams() {
        assertEquals("/api/v1/cases", QueryCatalog.uri("review_cases", Map.of("limit", "5", "x", "y")).toString());
    }

    @Test
    void recentPayments_clampsLimit_andIgnoresGarbage() {
        assertEquals("/api/v1/payments?limit=200", QueryCatalog.uri("recent_payments", Map.of("limit", "9999")).toString());
        assertEquals("/api/v1/payments?limit=50", QueryCatalog.uri("recent_payments", Map.of("limit", "not-a-number")).toString());
    }

    @Test
    void ordersByStatus_normalisesStatus_dropsUnknownParams() {
        assertEquals("/api/v1/orders/all?limit=50&status=CONFIRMED",
                QueryCatalog.uri("orders_by_status", Map.of("status", "confirmed", "evil", "' OR 1=1")).toString());
    }

    @Test
    void ordersByStatus_rejectsUnknownStatus() {
        assertThrows(IllegalArgumentException.class,
                () -> QueryCatalog.uri("orders_by_status", Map.of("status", "WHATEVER")));
    }

    @Test
    void categoryBreakdown_normalisesKind_dropsUnknownParams() {
        assertEquals("/api/v1/payments/breakdown?kind=refund",
                QueryCatalog.uri("category_breakdown", Map.of("kind", "REFUND", "evil", "' OR 1=1")).toString());
        assertEquals("/api/v1/payments/breakdown", QueryCatalog.uri("category_breakdown", Map.of()).toString());
    }

    @Test
    void categoryBreakdown_rejectsUnknownKind() {
        assertThrows(IllegalArgumentException.class,
                () -> QueryCatalog.uri("category_breakdown", Map.of("kind", "wallets")));
    }

    static final Instant MARCH_FIRST = Instant.parse("2026-03-01T00:30:00Z");

    @ParameterizedTest
    @CsvSource({
            // 00:30 on 1 March, so yesterday and last_month cross a month boundary (2026 is not a leap year)
            "today,        2026-03-01T00:30:00Z, 2026-03-01T00:00:00Z, 2026-03-01T00:30:00Z",
            "yesterday,    2026-03-01T00:30:00Z, 2026-02-28T00:00:00Z, 2026-03-01T00:00:00Z",
            "last_7_days,  2026-03-01T00:30:00Z, 2026-02-22T00:30:00Z, 2026-03-01T00:30:00Z",
            "last_30_days, 2026-03-01T00:30:00Z, 2026-01-30T00:30:00Z, 2026-03-01T00:30:00Z",
            "this_month,   2026-03-01T00:30:00Z, 2026-03-01T00:00:00Z, 2026-03-01T00:30:00Z",
            "last_month,   2026-03-01T00:30:00Z, 2026-02-01T00:00:00Z, 2026-03-01T00:00:00Z",
            // mid-month, and across a year boundary
            "this_month,   2026-12-19T15:45:10Z, 2026-12-01T00:00:00Z, 2026-12-19T15:45:10Z",
            "last_month,   2027-01-10T08:00:00Z, 2026-12-01T00:00:00Z, 2027-01-01T00:00:00Z",
            "yesterday,    2027-01-01T09:00:00Z, 2026-12-31T00:00:00Z, 2027-01-01T00:00:00Z"})
    void refundTotal_mapsEachPeriodToItsUtcWindow(String period, String now, String from, String to) {
        assertEquals(totals(from, to), QueryCatalog.uri("refund_total", Map.of("period", period), Instant.parse(now)).toString());
    }

    @Test
    void refundTotal_periodIsCaseInsensitive() {
        assertEquals(totals("2026-02-22T00:30:00Z", "2026-03-01T00:30:00Z"),
                QueryCatalog.uri("refund_total", Map.of("period", "  Last_7_DAYS "), MARCH_FIRST).toString());
    }

    @Test
    void refundTotal_kindIsAlwaysRefund_andUnknownParamsAreDropped() {
        var params = Map.of("period", "today", "kind", "payment", "from", "1970-01-01T00:00:00Z", "evil", "' OR 1=1");
        assertEquals(totals("2026-03-01T00:00:00Z", "2026-03-01T00:30:00Z"),
                QueryCatalog.uri("refund_total", params, MARCH_FIRST).toString());
    }

    @Test
    void refundTotal_rejectsMissingPeriod() {
        assertThrows(IllegalArgumentException.class, () -> QueryCatalog.uri("refund_total", Map.of(), MARCH_FIRST));
        assertThrows(IllegalArgumentException.class,
                () -> QueryCatalog.uri("refund_total", Map.of("kind", "refund"), MARCH_FIRST));
    }

    @ParameterizedTest
    @ValueSource(strings = {"last_week", "forever", "", "2026-01-01T00:00:00Z", "today' OR 1=1"})
    void refundTotal_rejectsUnknownPeriod(String period) {
        assertThrows(IllegalArgumentException.class,
                () -> QueryCatalog.uri("refund_total", Map.of("period", period), MARCH_FIRST));
    }

    /** The prompt's period list and the guard's switch can't drift apart: every advertised period is accepted. */
    @Test
    void refundTotal_everyAdvertisedPeriodIsAccepted() {
        assertTrue(QueryCatalog.TOOLS.get("refund_total").contains(QueryCatalog.PERIODS.toString()));
        for (var period : QueryCatalog.PERIODS) {
            assertTrue(QueryCatalog.uri("refund_total", Map.of("period", period), MARCH_FIRST).toString()
                    .startsWith("/api/v1/payments/totals?kind=refund&from="), period);
        }
    }

    private static String totals(String from, String to) {
        return "/api/v1/payments/totals?kind=refund&from=" + from + "&to=" + to;
    }
}
