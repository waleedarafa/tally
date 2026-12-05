package com.tally.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tally.invoicing.InvoicePaid;
import com.tally.invoicing.InvoiceStatus;
import com.tally.invoicing.InvoiceView;
import com.tally.payment.AttemptState;
import com.tally.payment.PaymentSucceeded;
import com.tally.payment.domain.PaymentAttempt;
import com.tally.payment.domain.PaymentAttempts;
import com.tally.shared.Money;
import com.tally.support.AbstractReconcilingTest;
import com.tally.support.FakeProvider;
import com.tally.support.Quiesce;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spike S-2 (Slice 6 brief, review of PR #103 finding 2): what happens when a person decides SUCCEEDED for an
 * EARLIER attempt that is UNKNOWN, while a LATER attempt has already succeeded — the provider charged twice for
 * one reference. ADR-026 (a) speaks of "an earlier UNKNOWN goes on to b", and PR-2's command acts on UNKNOWN
 * attempts, so this is the state PR-2 must handle. The person's decision endpoint does not exist yet (Slice 6
 * PR-2 will add it), so {@link Corrections#charged(PaymentAttempt, String)} stands in for it — the closest
 * existing write path that resolves an attempt as charged, the same stand-in Spike S-1 uses.
 *
 * <p><b>The state is built by hand.</b> Today's transitions cannot produce "earlier UNKNOWN + later attempt":
 * {@code PaymentService.collectAgain} retries only a DECLINED or TECHNICAL_FAILURE latest attempt, and there is
 * no DECLINED → UNKNOWN transition, so an earlier attempt that is UNKNOWN can never have a later sibling. The
 * database allows it (the partial unique index {@code payment_attempt_one_open_per_reference} of V21 forbids a
 * second attempt only while one is REQUESTED, SENT or UNKNOWN; here the earlier one is UNKNOWN and the inserted
 * one starts DECLINED), so the test inserts attempt 2 by JDBC — the same way UnknownResolutionIT does — and says
 * so. It matters anyway: PR-2's command acts on UNKNOWN attempts, and a person decides from what they see at the
 * provider, which can be two charges for one reference.</p>
 *
 * <p><b>Observed results:</b></p>
 * <ul>
 *   <li>{@link #personDecisionOnEarlierUnknownAttemptRepeatsTheSequenceOfTheFirstGap()}: the decision is allowed
 *       (no exception), both attempts end SUCCEEDED, and the request's outcome stays SUCCEEDED. But the person's
 *       {@code PaymentSucceeded} carries the request's unchanged version: its sequence EQUALS the first event's.
 *       That breaks CLAUDE.md rule 7 (never two events with the same sequence), because {@code settle} changes
 *       nothing when the outcome is already SUCCEEDED, so the request's {@code @Version} — and with it the
 *       sequence — does not move.</li>
 *   <li>{@link #invoicingPaysTheInvoiceOnceWhileTheDoubleChargeRemainsGap()}: Invoicing receives a second
 *       {@code PaymentSucceeded} for the same reference but changes nothing: the invoice is already PAID, so no
 *       duplicate {@code InvoicePaid} is published. This does NOT undo the double charge — there are two charges
 *       at the provider for one reference ({@code ch_later} and {@code ch_person}) and the household needs a
 *       refund. Recommendation for PR-2 (a recommendation, not a decision): refuse such a decision, or flag it as
 *       refund due / mismatch.</li>
 * </ul>
 */
class SpikeS2DecisionOnEarlierAttemptIT extends AbstractReconcilingTest {

    static class Captured {
        final List<PaymentSucceeded> succeeded = new CopyOnWriteArrayList<>();
        final List<InvoicePaid> paid = new CopyOnWriteArrayList<>();

        @EventListener
        void on(PaymentSucceeded event) {
            succeeded.add(event);
        }

        @EventListener
        void on(InvoicePaid event) {
            paid.add(event);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Capture {
        @Bean
        Captured captured() {
            return new Captured();
        }
    }

    @Autowired
    Corrections corrections;

    @Autowired
    PaymentAttempts attempts;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    Captured captured;

    /**
     * The provider circuit breaker counts every TIMEOUT_AFTER_CHARGE call as a failure and opens after five.
     * Its wait is measured on this context's clock, which never moves by itself, so an OPEN breaker would stay
     * open for the whole run and hold every later attempt back at REQUESTED (awaitAttempt would time out).
     * Advancing past the 30 s window lets each test's first call transition the breaker to half-open, where one
     * trial call is allowed: that call times out, which is exactly what these tests need for an UNKNOWN attempt.
     */
    @BeforeEach
    void letTheBreakerRecover() {
        clock.advance(Duration.ofSeconds(31));
    }

    /**
     * The main scenario, built by hand (see the class Javadoc): attempt 1 is UNKNOWN (TIMEOUT_AFTER_CHARGE),
     * attempt 2 is inserted as DECLINED and then corrected to SUCCEEDED with charge {@code ch_later} — that
     * settles the request OPEN → SUCCEEDED and publishes PaymentSucceeded #1. The person then decides SUCCEEDED
     * for the earlier UNKNOWN attempt ({@code ch_person}): allowed, no exception, both attempts SUCCEEDED. But
     * {@code settle} finds the outcome already SUCCEEDED and changes nothing, so the request's version — and the
     * sequence of PaymentSucceeded #2 — does not move: event #2 REPEATS event #1's sequence. That breaks
     * CLAUDE.md rule 7 (never two events with the same sequence); this test pins that observed gap.
     */
    @Test
    void personDecisionOnEarlierUnknownAttemptRepeatsTheSequenceOfTheFirstGap() {
        // Attempt 1: UNKNOWN through the real flow, linked to an OPEN collection request.
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S2-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        // Attempt 2: inserted by hand as DECLINED for the same reference and request (see class Javadoc).
        UUID secondId = insertDeclinedSecondAttempt(reference, UUID.randomUUID());

        // The later charge is recorded first: DECLINED → SUCCEEDED via RESOLVED_CHARGED settles the request
        // OPEN → SUCCEEDED (version bumped) and publishes PaymentSucceeded #1 with its real sequence.
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt second = attempts.find(secondId).orElseThrow();
            assertThat(second.state()).as("attempt 2 starts DECLINED").isEqualTo(AttemptState.DECLINED);
            corrections.charged(second, "ch_later");
        });
        await().atMost(Duration.ofSeconds(15)).until(() -> succeededFor(reference).size() == 1);

        // The person's decision on the EARLIER UNKNOWN attempt: allowed, no exception.
        UUID firstId = jdbc.queryForObject(
                "SELECT id FROM payment.payment_attempt WHERE reference = ? AND number = 1",
                UUID.class, reference);
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt first = attempts.find(firstId).orElseThrow();
            assertThat(first.state()).as("attempt 1 is UNKNOWN before the decision").isEqualTo(AttemptState.UNKNOWN);
            corrections.charged(first, "ch_person");
        });
        await().atMost(Duration.ofSeconds(15)).until(() -> succeededFor(reference).size() == 2);

        // Both attempts end SUCCEEDED, each with its own charge id; the request's outcome stays SUCCEEDED.
        assertThat(stateOf(firstId)).as("attempt 1 after the person's decision").isEqualTo("SUCCEEDED");
        assertThat(stateOf(secondId)).as("attempt 2 after the correction").isEqualTo("SUCCEEDED");
        String outcome = jdbc.queryForObject(
                "SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).as("the request stays settled").isEqualTo("SUCCEEDED");

        // The events: two PaymentSucceeded with different charge ids — but the SAME sequence. settle() changed
        // nothing (outcome was already SUCCEEDED), so the request's version did not move and event #2 repeats
        // event #1's sequence. CLAUDE.md rule 7 says never two events with the same sequence: this is a gap.
        PaymentSucceeded laterAttemptEvent = succeededByChargeId(reference, "ch_later");
        PaymentSucceeded personEvent = succeededByChargeId(reference, "ch_person");
        assertThat(laterAttemptEvent.sequence()).as("the first event's sequence").isNotNull();
        assertThat(personEvent.sequence())
                .as("the person's event repeats the request's unchanged version: same sequence as the first "
                        + "event (CLAUDE.md rule 7 forbids two events with one sequence)")
                .isEqualTo(laterAttemptEvent.sequence());
    }

    /**
     * With a real invoice behind the reference: Invoicing receives the person's second {@code PaymentSucceeded}
     * for the same reference, but changes nothing — the invoice is already PAID (paid by the first event), so no
     * duplicate {@code InvoicePaid} is published. This does NOT undo the double charge: there are two charges at
     * the provider for one reference ({@code ch_later} and {@code ch_person}) and the household needs a refund.
     * Recommendation for PR-2 (a recommendation, not a decision): refuse such a decision, or flag it as refund
     * due / mismatch. The state is built by hand; see the class Javadoc.
     */
    @Test
    void invoicingPaysTheInvoiceOnceWhileTheDoubleChargeRemainsGap() {
        // A real renewal invoice whose first attempt goes UNKNOWN (TIMEOUT_AFTER_CHARGE): declinedRenewal cannot
        // be used because it waits for a Collections case, and a case opens only on a decline.
        InvoiceView renewal = renewalInvoice("TIMEOUT_AFTER_CHARGE");
        UUID account = renewal.accountId();
        String reference = renewal.paymentReference();
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        // Attempt 2 by hand as DECLINED, then corrected to SUCCEEDED: PaymentSucceeded #1 pays the invoice once.
        UUID secondId = insertDeclinedSecondAttempt(reference, account);
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt second = attempts.find(secondId).orElseThrow();
            corrections.charged(second, "ch_later");
        });
        await().atMost(Duration.ofSeconds(15)).until(() -> paidFor(reference).size() == 1);

        // The person's decision on the earlier UNKNOWN attempt: PaymentSucceeded #2 for the same reference.
        UUID firstId = jdbc.queryForObject(
                "SELECT id FROM payment.payment_attempt WHERE reference = ? AND number = 1",
                UUID.class, reference);
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt first = attempts.find(firstId).orElseThrow();
            corrections.charged(first, "ch_person");
        });
        await().atMost(Duration.ofSeconds(15)).until(() -> succeededFor(reference).stream()
                .anyMatch(event -> "ch_person".equals(event.chargeId())));

        // Invoicing changes nothing: the invoice is already PAID, so no duplicate InvoicePaid is published.
        assertThat(paidFor(reference)).as("the invoice is paid exactly once").hasSize(1);
        InvoiceView after = invoicing.invoicesFor(account).getLast();
        assertThat(after.status()).isEqualTo(InvoiceStatus.PAID);
    }

    /**
     * A renewal invoice like {@code declinedRenewal}, minus its wait for a Collections case: a case opens only on
     * a decline, and this scenario's first attempt is UNKNOWN. Everything else is the same steps: subscribe, let
     * the first invoice pay, quiesce, move to the renewal period in {@code mode}, return the renewal invoice.
     */
    private InvoiceView renewalInvoice(String mode) {
        UUID account = subscribedAccount();
        await().atMost(Duration.ofSeconds(15)).until(() -> firstInvoice(account).status() == InvoiceStatus.PAID);
        Quiesce.untilIdle(jdbc, clock, List.of(account), Duration.ofSeconds(15));
        FakeProvider.mode(mode);
        clock.set(firstInvoice(account).periodEnd().atStartOfDay(LONDON).toInstant());
        await().atMost(Duration.ofSeconds(15)).until(() -> invoicing.invoicesFor(account).size() == 2);
        return invoicing.invoicesFor(account).getLast();
    }

    /**
     * Inserts a second attempt for {@code reference} by JDBC: number 2, state DECLINED (failure reason HARD),
     * the same request as attempt 1, its own idempotency key ({@code reference}:2). The database allows it: the
     * partial unique index forbids a second attempt only while one is REQUESTED, SENT or UNKNOWN. Today's
     * transitions cannot produce this state (see class Javadoc); UnknownResolutionIT inserts rows the same way.
     */
    private UUID insertDeclinedSecondAttempt(String reference, UUID accountId) {
        UUID requestId = jdbc.queryForObject(
                "SELECT id FROM payment.collection_request WHERE reference = ?", UUID.class, reference);
        UUID secondId = UUID.randomUUID();
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        jdbc.update("INSERT INTO payment.payment_attempt (id, request_id, reference, number, account_id,"
                + " amount_minor, currency, payment_token, state, failure_reason, created_at, updated_at,"
                + " sent_at, idempotency_key) VALUES (?, ?, ?, 2, ?, 999, 'USD', ?, 'DECLINED', 'HARD',"
                + " ?, ?, ?, ?)",
                secondId, requestId, reference, accountId, FakeProvider.token(), now, now, now.minusMinutes(10),
                reference + ":2");
        return secondId;
    }

    private String stateOf(UUID attempt) {
        return jdbc.queryForObject("SELECT state FROM payment.payment_attempt WHERE id = ?", String.class, attempt);
    }

    private List<PaymentSucceeded> succeededFor(String reference) {
        return captured.succeeded.stream().filter(event -> event.reference().equals(reference)).toList();
    }

    private PaymentSucceeded succeededByChargeId(String reference, String chargeId) {
        return succeededFor(reference).stream()
                .filter(event -> chargeId.equals(event.chargeId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no PaymentSucceeded with charge id " + chargeId));
    }

    private List<InvoicePaid> paidFor(String reference) {
        return captured.paid.stream().filter(event -> event.paymentReference().equals(reference)).toList();
    }
}