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
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spike S-2 (Slice 6 brief): what do {@code Corrections} and the collection request do when a person decides SUCCEEDED for an attempt that is not the latest of its reference? ADR-026 says "an earlier attempt learns nothing from the lookup". Is the decision allowed, and what does Invoicing see?
 *
 * <p>Scenario: a reference has two attempts. The first (number 1) is DECLINED. Collections asks for retry; the second (number 2) becomes SUCCEEDED. Now a person looks at the provider's dashboard, sees a charge for the reference, and decides SUCCEEDED for the <em>first</em> attempt (the earlier one). The person's decision endpoint does not exist yet (Slice 6 PR-2 will add it), so {@link Corrections#charged(PaymentAttempt, String)} stands in for it — the closest existing write path that resolves an attempt as charged, the same stand-in Spike S-1 uses.</p>
 *
 * <p><b>Observed results:</b></p>
 * <ul>
 *   <li>{@link #decisionOnEarlierAttemptIsAllowedButRedundant()}: the decision is allowed — the transition table permits DECLINED → SUCCEEDED via {@code RESOLVED_CHARGED}, and the correction persists (the first attempt carries the person's charge id). The collection request's outcome stays SUCCEEDED: it was already settled by the second attempt, and {@code settle} changes nothing when the outcome is unchanged. No new attempt is created.</li>
 *   <li>{@link #decisionOnEarlierAttemptDoesNotCreateNewAttempt()}: after a real correction of the earlier attempt, the reference still has exactly two attempts — deciding does not trigger another retry.</li>
 *   <li>{@link #invoicingSeesASecondSuccessButPaysTheInvoiceOnlyOnce()}: with a real invoice behind the reference, Invoicing receives a second {@code PaymentSucceeded} for the same reference (the person's), but changes nothing: the invoice is already PAID, so {@code Invoice.paid()} returns false and no duplicate {@code InvoicePaid} is published.</li>
 * </ul>
 *
 * <p><b>Finding:</b> a decision on an earlier attempt is allowed but redundant — the collection request and Invoicing are already settled by the later attempt's success, and neither reacts twice.</p>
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
     * The decision is allowed and persists, but it changes nothing that was not already settled: the collection
     * request's outcome stays SUCCEEDED (the second attempt settled it) and no new attempt appears.
     */
    @Test
    void decisionOnEarlierAttemptIsAllowedButRedundant() {
        // Use DECLINE_HARD mode to create a declined first attempt.
        FakeProvider.mode("DECLINE_HARD(100)");
        String reference = "SPIKE-S2-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.DECLINED, Duration.ofSeconds(15));

        // Collections asks for retry: a second attempt is created.
        FakeProvider.mode("NORMAL");
        payments.collectAgain(reference, 1);
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM payment.payment_attempt WHERE reference = ?", Integer.class, reference);
            return count != null && count == 2;
        });

        // Second attempt: make it SUCCEEDED (simulating the provider charging).
        awaitAttempt(reference, AttemptState.SUCCEEDED, Duration.ofSeconds(15));

        // Now a person decides SUCCEEDED for the *first* attempt (the earlier one).
        // The transition table allows DECLINED → SUCCEEDED via RESOLVED_CHARGED.
        // We need to find the first attempt explicitly, not use latestFor().
        UUID firstId = jdbc.queryForObject(
                "SELECT id FROM payment.payment_attempt WHERE reference = ? AND number = 1",
                UUID.class, reference);
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt firstAttempt = attempts.find(firstId).orElseThrow();
            assertThat(firstAttempt.number()).as("still on attempt 1").isEqualTo(1);
            corrections.charged(firstAttempt, "ch_person");
        });

        // The decision is allowed and persists: the first attempt is now SUCCEEDED with the person's charge id.
        String firstChargeId = jdbc.queryForObject("SELECT charge_id FROM payment.payment_attempt WHERE reference = ? AND number = 1", String.class, reference);
        assertThat(firstChargeId).isEqualTo("ch_person");

        // The collection request was already settled by the second attempt: its outcome is unchanged.
        String outcome = jdbc.queryForObject("SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).isEqualTo("SUCCEEDED");

        // And no new attempt appears: deciding does not trigger another retry.
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM payment.payment_attempt WHERE reference = ?", Integer.class, reference);
        assertThat(count).as("no new attempt is created").isEqualTo(2);
    }

    /**
     * Deciding on the earlier attempt changes an existing attempt; it does not create a third one.
     */
    @Test
    void decisionOnEarlierAttemptDoesNotCreateNewAttempt() {
        // Use DECLINE_HARD mode to create a declined first attempt.
        FakeProvider.mode("DECLINE_HARD(100)");
        String reference = "SPIKE-S2B-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.DECLINED, Duration.ofSeconds(15));

        // Collections asks for retry: a second attempt is created.
        FakeProvider.mode("NORMAL");
        payments.collectAgain(reference, 1);
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM payment.payment_attempt WHERE reference = ?", Integer.class, reference);
            return count != null && count == 2;
        });

        // Second attempt: make it SUCCEEDED.
        awaitAttempt(reference, AttemptState.SUCCEEDED, Duration.ofSeconds(15));

        // Count attempts before the person's decision on the earlier one.
        Integer countBefore = jdbc.queryForObject("SELECT COUNT(*) FROM payment.payment_attempt WHERE reference = ?", Integer.class, reference);

        // Person decides SUCCEEDED for the first attempt.
        UUID firstId = jdbc.queryForObject(
                "SELECT id FROM payment.payment_attempt WHERE reference = ? AND number = 1",
                UUID.class, reference);
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt firstAttempt = attempts.find(firstId).orElseThrow();
            assertThat(firstAttempt.number()).as("still on attempt 1").isEqualTo(1);
            corrections.charged(firstAttempt, "ch_person");
        });

        // No new attempt is created: the decision changes an existing attempt, it does not trigger a retry.
        Integer countAfter = jdbc.queryForObject("SELECT COUNT(*) FROM payment.payment_attempt WHERE reference = ?", Integer.class, reference);
        assertThat(countAfter).isEqualTo(countBefore);
    }

    /**
     * With a real invoice behind the reference: Invoicing receives the person's second {@code PaymentSucceeded}
     * for the same reference, but the invoice is already PAID, so nothing changes and no duplicate
     * {@code InvoicePaid} is published.
     */
    @Test
    void invoicingSeesASecondSuccessButPaysTheInvoiceOnlyOnce() {
        FakeProvider.mode("NORMAL");
        // A renewal whose first attempt is declined, then retried and charged: the invoice ends up PAID.
        // declinedRenewal opens its own subscription; the account comes from the returned invoice.
        InvoiceView renewal = declinedRenewal("DECLINE_HARD(100)");
        UUID account = renewal.accountId();
        String reference = renewal.paymentReference();

        // Collections asks for retry; the second attempt succeeds. Invoicing sees its PaymentSucceeded
        // and pays the invoice exactly once.
        FakeProvider.mode("NORMAL");
        payments.collectAgain(reference, 1);
        awaitAttempt(reference, AttemptState.SUCCEEDED, Duration.ofSeconds(15));
        await().atMost(Duration.ofSeconds(15)).until(() -> paidFor(reference).size() == 1);

        // Now a person decides SUCCEEDED for the *first* (declined) attempt.
        UUID firstId = jdbc.queryForObject(
                "SELECT id FROM payment.payment_attempt WHERE reference = ? AND number = 1",
                UUID.class, reference);
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt firstAttempt = attempts.find(firstId).orElseThrow();
            assertThat(firstAttempt.number()).as("still on attempt 1").isEqualTo(1);
            corrections.charged(firstAttempt, "ch_person");
        });

        // Invoicing sees a second PaymentSucceeded for the same reference — the person's, carrying their charge id.
        await().atMost(Duration.ofSeconds(15)).until(() -> succeededFor(reference).stream()
                .anyMatch(event -> "ch_person".equals(event.chargeId())));

        // But it changes nothing: the invoice is already PAID, so Invoice.paid() returns false and no
        // duplicate InvoicePaid is published.
        assertThat(paidFor(reference)).as("the invoice is paid exactly once").hasSize(1);
        InvoiceView after = invoicing.invoicesFor(account).getLast();
        assertThat(after.status()).isEqualTo(InvoiceStatus.PAID);
    }

    private List<PaymentSucceeded> succeededFor(String reference) {
        return captured.succeeded.stream().filter(event -> event.reference().equals(reference)).toList();
    }

    private List<InvoicePaid> paidFor(String reference) {
        return captured.paid.stream().filter(event -> event.paymentReference().equals(reference)).toList();
    }
}
