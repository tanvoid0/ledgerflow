package io.ledgerflow.payment;

import io.ledgerflow.events.EventEnvelope;
import io.ledgerflow.events.payment.PaymentCaptured;
import io.ledgerflow.events.payment.PaymentFailed;
import io.ledgerflow.events.payment.PaymentRefunded;
import io.ledgerflow.payment.application.Enrichment;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase 3: the async enrichment listener against a real broker + database. The LLM is left unconfigured
 * (blank url), so every event falls back to "uncategorised" — which is exactly the "platform down, the
 * stream still projects" guarantee, proven without a live model. Replaying an event must not double-write.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {"management.tracing.export.otlp.enabled=false", "llm.url="})
@WithMockUser(roles = "account-read")
class PaymentEnrichmentIT {

    static final UUID ACCOUNT = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;
    @Autowired MockMvcTester mvc;
    @Autowired Enrichment enrichment;

    @Test
    void capturedAndRefunded_projectUncategorised_andReplayDoesNotDoubleWrite() {
        var captured = UUID.randomUUID();
        var envelope = EventEnvelope.of(PaymentCaptured.TYPE, captured, 1, "req-1", "req-1",
                new PaymentCaptured(captured, ACCOUNT, 4500, "GBP"));
        send(envelope);
        await().untilAsserted(() -> assertThat(row(captured, Enrichment.PAYMENT)).isEqualTo("uncategorised"));

        var refunded = UUID.randomUUID();
        send(EventEnvelope.of(PaymentRefunded.TYPE, refunded, 1, "req-2", "req-2",
                new PaymentRefunded(refunded, ACCOUNT, 1200, "GBP")));
        await().untilAsserted(() -> assertThat(row(refunded, Enrichment.REFUND)).isEqualTo("uncategorised"));

        // the identical envelope (same eventId) again: the inbox claim and the (payment_id, kind) key both hold the line
        send(envelope);
        send(envelope);
        await().untilAsserted(() -> assertThat(handled(envelope.eventId())).isTrue());
        assertThat(count(captured)).isEqualTo(1);

        // the refund breakdown the assistant will group on
        var refunds = db.sql("SELECT count(*) FROM payment_enrichment WHERE kind = 'refund' AND category = 'uncategorised'")
                .query(Integer.class).single();
        assertThat(refunds).isEqualTo(1);
    }

    @Test
    void paymentFailed_isNotProjected() {
        var failed = UUID.randomUUID();
        send(EventEnvelope.of(PaymentFailed.TYPE, failed, 1, "req-3", "req-3",
                new PaymentFailed(failed, "TIMED_OUT", "RESERVE", ACCOUNT, 4500, "GBP")));
        // a captured after it: when its row lands, the failed ahead of it on the topic has already been seen and skipped
        var captured = UUID.randomUUID();
        send(EventEnvelope.of(PaymentCaptured.TYPE, captured, 1, "req-4", "req-4",
                new PaymentCaptured(captured, ACCOUNT, 500, "GBP")));
        await().untilAsserted(() -> assertThat(count(captured)).isEqualTo(1));
        assertThat(count(failed)).isZero();
    }

    /**
     * The read side of the assistant's refund_total. Rows are written straight into the read model with a chosen
     * created_at, in 2001, so the window is exact and no row the listener tests project (at now()) can fall inside it.
     */
    @Test
    void totals_countTheAskedKindPerCurrency_inAHalfOpenWindow() {
        var from = Instant.parse("2001-03-01T00:00:00Z");
        var to = Instant.parse("2001-03-02T00:00:00Z");
        enriched(Enrichment.REFUND, "it-totals", 1000, "GBP", from);                               // on from: in
        enriched(Enrichment.REFUND, "it-totals", 2000, "GBP", to.minus(1, ChronoUnit.MICROS));     // the last instant before to: in
        enriched(Enrichment.REFUND, "it-totals", 700, "EUR", from.plusSeconds(60));                // another currency: its own row
        enriched(Enrichment.REFUND, "it-totals", 9000, "GBP", to);                                 // on to: out
        enriched(Enrichment.REFUND, "it-totals", 9000, "GBP", from.minus(1, ChronoUnit.MICROS));   // just before from: out
        enriched(Enrichment.PAYMENT, "it-totals", 9000, "GBP", from.plusSeconds(60));              // a payment: out

        var res = mvc.get().uri("/api/v1/payments/totals")
                .param("kind", "REFUND").param("from", from.toString()).param("to", to.toString()).exchange();
        assertThat(res).hasStatusOk();
        assertThat(res).bodyJson().extractingPath("$.kind").isEqualTo("refund");
        assertThat(res).bodyJson().extractingPath("$.from").isEqualTo("2001-03-01T00:00:00Z");
        assertThat(res).bodyJson().extractingPath("$.to").isEqualTo("2001-03-02T00:00:00Z");
        // ordered by currency, never one sum across them
        assertThat(res).bodyJson().extractingPath("$.totals[*].currency").isEqualTo(List.of("EUR", "GBP"));
        assertThat(res).bodyJson().extractingPath("$.totals[*].count").isEqualTo(List.of(1, 2));
        assertThat(res).bodyJson().extractingPath("$.totals[*].totalMinor").isEqualTo(List.of(700, 3000));

        // the payment in the same window is the only payment there
        var payments = mvc.get().uri("/api/v1/payments/totals")
                .param("kind", "payment").param("from", from.toString()).param("to", to.toString()).exchange();
        assertThat(payments).bodyJson().extractingPath("$.totals[*].totalMinor").isEqualTo(List.of(9000));
    }

    @Test
    void totals_ofAnEmptyWindow_isAnEmptyList() {
        var from = Instant.parse("2001-06-01T00:00:00Z");
        var to = Instant.parse("2001-06-02T00:00:00Z");
        enriched(Enrichment.REFUND, "it-totals", 1000, "GBP", to);   // on to: out, so the window holds nothing

        var res = mvc.get().uri("/api/v1/payments/totals")
                .param("kind", "refund").param("from", from.toString()).param("to", to.toString()).exchange();
        assertThat(res).hasStatusOk();
        assertThat(res).bodyJson().extractingPath("$.totals").isEqualTo(List.of());

        // from == to ("today" asked at exactly midnight UTC) is an empty window, not a 400
        var instant = mvc.get().uri("/api/v1/payments/totals")
                .param("kind", "refund").param("from", to.toString()).param("to", to.toString()).exchange();
        assertThat(instant).hasStatusOk();
        assertThat(instant).bodyJson().extractingPath("$.totals").isEqualTo(List.of());
    }

    @Test
    void totals_rejectBadInputWith400() {
        var from = "2001-03-01T00:00:00Z";
        var to = "2001-03-02T00:00:00Z";
        assertThat(totals(null, from, to)).hasStatus(400);                       // kind missing
        assertThat(totals("wallets", from, to)).hasStatus(400);                  // kind unknown
        assertThat(totals("refund", null, to)).hasStatus(400);                   // from missing
        assertThat(totals("refund", from, null)).hasStatus(400);                 // to missing
        assertThat(totals("refund", "yesterday", to)).hasStatus(400);            // unparseable
        assertThat(totals("refund", to, from)).hasStatus(400);                   // backwards
        assertThat(totals("refund", from, "2002-03-03T00:00:00Z")).hasStatus(400);   // 367 days
    }

    /** The fix: 10 GBP and 10 EUR in one category are two rows, not "20". */
    @Test
    void breakdown_groupsPerCurrency_neverMixingThem() {
        var category = "it-mixed-" + UUID.randomUUID().toString().substring(0, 8);
        var now = Instant.now();
        enriched(Enrichment.REFUND, category, 1000, "GBP", now);
        enriched(Enrichment.REFUND, category, 2000, "GBP", now);
        enriched(Enrichment.REFUND, category, 700, "EUR", now);
        enriched(Enrichment.PAYMENT, category, 5000, "GBP", now);   // the other kind: not in a refund breakdown

        var rows = enrichment.breakdown(Enrichment.REFUND).stream().filter(b -> b.category().equals(category)).toList();
        assertThat(rows).containsExactly(   // count DESC, then category, then currency
                new Enrichment.Breakdown(category, "GBP", 2, 3000),
                new Enrichment.Breakdown(category, "EUR", 1, 700));
    }

    private MvcTestResult totals(String kind, String from, String to) {
        var req = mvc.get().uri("/api/v1/payments/totals");
        if (kind != null) req.param("kind", kind);
        if (from != null) req.param("from", from);
        if (to != null) req.param("to", to);
        return req.exchange();
    }

    /** A projected row with a chosen created_at: what the listener writes, minus waiting on the broker. */
    private void enriched(String kind, String category, long amountMinor, String currency, Instant createdAt) {
        db.sql("""
                        INSERT INTO payment_enrichment (payment_id, kind, category, reason_summary, amount_minor, currency, created_at)
                        VALUES (:id, :kind, :category, 'it fixture', :amount, :currency, :at)
                        """)
                .param("id", UUID.randomUUID()).param("kind", kind).param("category", category)
                .param("amount", amountMinor).param("currency", currency).param("at", createdAt.atOffset(ZoneOffset.UTC))
                .update();
    }

    private void send(EventEnvelope<?> envelope) {
        kafka.send(PaymentCaptured.TOPIC, envelope.aggregateId().toString(), json.writeValueAsString(envelope));
    }

    private String row(UUID paymentId, String kind) {
        return db.sql("SELECT category FROM payment_enrichment WHERE payment_id = :id AND kind = :kind")
                .param("id", paymentId).param("kind", kind).query(String.class).optional().orElse(null);
    }

    private int count(UUID paymentId) {
        return db.sql("SELECT count(*) FROM payment_enrichment WHERE payment_id = :id").param("id", paymentId)
                .query(Integer.class).single();
    }

    private boolean handled(UUID eventId) {
        return db.sql("SELECT count(*) FROM processed_events WHERE event_id = :id").param("id", eventId)
                .query(Integer.class).single() == 1;
    }
}
