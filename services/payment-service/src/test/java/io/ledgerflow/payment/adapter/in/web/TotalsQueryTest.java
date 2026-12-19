package io.ledgerflow.payment.adapter.in.web;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Every rule /totals answers 400 for, without a context: the controller only maps the exception. */
class TotalsQueryTest {

    static final String FROM = "2026-12-12T00:00:00Z";
    static final String TO = "2026-12-13T00:00:00Z";

    @Test
    void valid_lowercasesKind_andParsesTheWindow() {
        var q = TotalsQuery.parse("Refund", FROM, TO);
        assertEquals("refund", q.kind());
        assertEquals(Instant.parse(FROM), q.from());
        assertEquals(Instant.parse(TO), q.to());
        assertEquals("payment", TotalsQuery.parse("PAYMENT", FROM, TO).kind());
    }

    @Test
    void missingOrUnknownKind_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse(null, FROM, TO));
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("", FROM, TO));
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("wallets", FROM, TO));
    }

    @Test
    void missingOrUnparseableInstant_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("refund", null, TO));
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("refund", FROM, null));
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("refund", "yesterday", TO));
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("refund", "2026-12-12", TO));   // a date, not an instant
    }

    @Test
    void anInstantPostgresCannotHold_isRejected_notLeftToFailInSql() {
        // parses in Java, but past timestamptz's 294276 AD: without the bound this was a 500
        assertThrows(IllegalArgumentException.class,
                () -> TotalsQuery.parse("refund", "+300000-01-01T00:00:00Z", "+300000-01-02T00:00:00Z"));
        assertThrows(IllegalArgumentException.class,
                () -> TotalsQuery.parse("refund", "-5000-01-01T00:00:00Z", "-5000-01-02T00:00:00Z"));
        assertThrows(IllegalArgumentException.class,
                () -> TotalsQuery.parse("refund", "1969-12-31T00:00:00Z", "1970-01-01T00:00:00Z"));
        assertEquals(TotalsQuery.MAX, TotalsQuery.parse("refund", "9999-12-31T00:00:00Z", TotalsQuery.MAX.toString()).to());
    }

    @Test
    void anEmptyWindow_isAllowed_aBackwardsOneIsRejected() {
        var empty = TotalsQuery.parse("refund", FROM, FROM);   // "today" at exactly midnight UTC
        assertEquals(empty.from(), empty.to());
        assertThrows(IllegalArgumentException.class, () -> TotalsQuery.parse("refund", TO, FROM));
    }

    @Test
    void theSpanIsCappedAt366Days_inclusive() {
        var from = Instant.parse(FROM);
        var atCap = from.plus(TotalsQuery.MAX_SPAN);
        assertEquals(atCap, TotalsQuery.parse("refund", FROM, atCap.toString()).to());
        assertThrows(IllegalArgumentException.class,
                () -> TotalsQuery.parse("refund", FROM, atCap.plusSeconds(1).toString()));
    }
}
