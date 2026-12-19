package io.ledgerflow.payment.adapter.in.web;

import io.ledgerflow.events.Money;
import io.ledgerflow.payment.application.Enrichment;
import io.ledgerflow.payment.application.Payments;
import io.ledgerflow.payment.domain.model.PaymentState;
import io.ledgerflow.starter.web.RequestIdFilter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
class PaymentController {

    private static final String LEDGER_WRITE = "ROLE_ledger-write";

    private final Payments payments;
    private final Enrichment enrichment;

    // Note: dev-only fault seam for the "charged, no ticket" scenario. Off by default; even when on it drops only
    // requests whose X-Request-Id starts with "fault-", so normal traffic is untouched. Never enabled in production.
    @Value("${ledgerflow.payment.fault.drop-response:false}")
    private boolean dropFaultResponse;

    /** amountMinor is held on, and later captured from, each wallet listed. beneficiary is optional: who the money is going to. */
    record PaymentRequest(@NotNull UUID accountId,
                          @NotEmpty List<String> wallets,
                          @Positive long amountMinor,
                          @NotBlank @Size(min = 3, max = 3) String currency,
                          @Size(max = 64) String beneficiary) {}

    /** The /totals answer echoes the window it counted, so the assistant phrases the period it was actually given. */
    record Totals(String kind, Instant from, Instant to, List<Enrichment.CurrencyTotal> totals) {}

    /**
     * 202, not 201: the payment exists, but three other services still have to answer. Poll the GET.
     * ledger-write (ops, scripts, k6) pays from any account; everyone else, ticketing's relayed customer included, only from their own.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    PaymentState start(@Valid @RequestBody PaymentRequest req, @AuthenticationPrincipal Jwt jwt, Authentication auth) {
        var own = req.accountId().toString().equals(jwt.getSubject());
        var canPayForAny = auth.getAuthorities().stream().anyMatch(a -> LEDGER_WRITE.equals(a.getAuthority()));
        if (!own && !canPayForAny) throw new ErrorResponseException(HttpStatus.FORBIDDEN);
        var state = payments.start(req.accountId(), req.wallets(), new Money(req.amountMinor(), req.currency()), req.beneficiary());
        // start() has committed: the payment exists and will capture. Dropping the 202 leaves the caller with no paymentId -
        // exactly the orphan ticketing's sweep + refund path (step 36) handles.
        var requestId = MDC.get(RequestIdFilter.MDC_KEY);
        if (dropFaultResponse && requestId != null && requestId.startsWith("fault-")) {
            throw new ErrorResponseException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return state;
    }

    @GetMapping("/{id}")
    PaymentState byId(@PathVariable UUID id) {
        return payments.find(id).orElseThrow(() -> new ErrorResponseException(HttpStatus.NOT_FOUND));
    }

    /** The newest payments, same shape as the single-payment GET. */
    @GetMapping
    List<PaymentState> list(@RequestParam(defaultValue = "50") int limit) {
        return payments.list(Math.clamp(limit, 1, 200));
    }

    /**
     * Phase 3: the LLM-derived category breakdown, so the assistant can answer "break refunds down by category".
     * Literal path, so it wins over /{id}. kind is optional: payment | refund, or omit for both.
     */
    @GetMapping("/breakdown")
    List<Enrichment.Breakdown> breakdown(@RequestParam(required = false) String kind) {
        if (kind != null && !Enrichment.PAYMENT.equals(kind) && !Enrichment.REFUND.equals(kind)) {
            throw new ErrorResponseException(HttpStatus.BAD_REQUEST);
        }
        return enrichment.breakdown(kind);
    }

    /**
     * The assistant's refund_total: how many of one kind, and how much, per currency in [from, to).
     * Staff-only like /breakdown (the chain's anyRequest). The params are optional to Spring only so that a missing
     * one takes the same 400 path as a bad one: {@link TotalsQuery} holds every rule.
     */
    @GetMapping("/totals")
    Totals totals(@RequestParam(required = false) String kind,
                  @RequestParam(required = false) String from,
                  @RequestParam(required = false) String to) {
        TotalsQuery q;
        try {
            q = TotalsQuery.parse(kind, from, to);
        } catch (IllegalArgumentException e) {
            throw new ErrorResponseException(HttpStatus.BAD_REQUEST, e);
        }
        return new Totals(q.kind(), q.from(), q.to(), enrichment.totals(q.kind(), q.from(), q.to()));
    }
}
