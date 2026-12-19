package io.ledgerflow.payment.adapter.in.web;

import io.ledgerflow.payment.application.Enrichment;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * The /totals request, validated before it reaches SQL. Pure, so every 400 rule is unit-tested without a context.
 * The span cap stops one call from aggregating the whole read model; the assistant never asks for more than a month.
 */
record TotalsQuery(String kind, Instant from, Instant to) {

    static final Duration MAX_SPAN = Duration.ofDays(366);

    /**
     * Instant.parse takes years far past what Postgres timestamptz holds (294276 AD), and such a bind fails in SQL
     * as a 500. Nothing in the read model predates the epoch, so anything outside these bounds is a bad request.
     */
    static final Instant MIN = Instant.EPOCH;
    static final Instant MAX = Instant.parse("9999-12-31T23:59:59Z");

    /**
     * Raw query params to a window [from, to), or IllegalArgumentException for anything the contract rejects.
     * from == to is an empty window, not an error: the gateway's "today" is [midnight, now), and at exactly midnight
     * those are the same instant. The honest answer there is "nothing yet", not a 400.
     */
    static TotalsQuery parse(String kind, String from, String to) {
        if (kind == null) throw new IllegalArgumentException("kind is required");
        var k = kind.toLowerCase(Locale.ROOT);
        if (!Enrichment.PAYMENT.equals(k) && !Enrichment.REFUND.equals(k)) {
            throw new IllegalArgumentException("kind must be payment or refund");
        }
        var start = instant("from", from);
        var end = instant("to", to);
        if (start.isAfter(end)) throw new IllegalArgumentException("from must not be after to");
        if (Duration.between(start, end).compareTo(MAX_SPAN) > 0) {
            throw new IllegalArgumentException("the window is over " + MAX_SPAN.toDays() + " days");
        }
        return new TotalsQuery(k, start, end);
    }

    private static Instant instant(String name, String value) {
        if (value == null) throw new IllegalArgumentException(name + " is required");
        Instant t;
        try {
            t = Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(name + " is not an ISO-8601 instant", e);
        }
        if (t.isBefore(MIN) || t.isAfter(MAX)) throw new IllegalArgumentException(name + " is out of range");
        return t;
    }
}
