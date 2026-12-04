package com.tally.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tally.payment.AttemptState;
import com.tally.payment.PaymentStatus;
import com.tally.payment.domain.PaymentAttempt;
import com.tally.payment.domain.PaymentAttempts;
import com.tally.shared.Money;
import com.tally.support.AbstractReconcilingTest;
import com.tally.support.FakeProvider;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spike S-1 (Slice 6 brief): the race in rule 4 — Reconciliation resolves an UNKNOWN attempt while a person's decision commits. With today's locking, does exactly one win, and does the loser fail cleanly?
 *
 * <p>The person's decision endpoint does not exist yet (Slice 6 PR-2 will add it), so {@link Corrections#charged(PaymentAttempt, String)} stands in for it: it is the closest existing write path that resolves an UNKNOWN attempt. Both threads call it on the same attempt.</p>
 *
 * <p><b>Observed results:</b></p>
 * <ul>
 *   <li>{@link #concurrentResolutionsHaveExactlyOneWinnerAndTheLoserGetsAnOptimisticLockFailure()}: exactly one thread returns normally; the other fails with {@code ObjectOptimisticLockingFailureException}. Which thread wins is non-deterministic.</li>
 *   <li>{@link #personFirstThenReconciliationIsRefused()} and {@link #reconciliationFirstThenPersonIsRefused()}: the second resolver fails with {@code IllegalStateException} ("RESOLVED_CHARGED is not allowed").</li>
 * </ul>
 *
 * <p><b>Finding:</b> in these tests the existing locks DO decide the race — exactly one winner, and the loser fails. The brief's stop condition for S-1 ("the existing locks cannot decide the race") is therefore NOT triggered by this evidence.</p>
 *
 * <p>Honest caveat: the loser's failure in the concurrent case is an {@code ObjectOptimisticLockingFailureException} raised on the {@link com.tally.payment.domain.CollectionRequest} row (which carries the {@code @Version}), not a domain exception. The {@link com.tally.payment.domain.PaymentAttempt} row itself has no version column.</p>
 */
class SpikeS1RacePersonVsReconciliationIT extends AbstractReconcilingTest {

    @Autowired
    Corrections corrections;

    @Autowired
    PaymentAttempts attempts;

    @Autowired
    TransactionTemplate transactions;

    /**
     * True concurrency: two threads resolve the same UNKNOWN attempt at the same time. Exactly one returns normally;
     * the other fails with {@code ObjectOptimisticLockingFailureException} from the CollectionRequest row.
     */
    @Test
    void concurrentResolutionsHaveExactlyOneWinnerAndTheLoserGetsAnOptimisticLockFailure() throws Exception {
        // Use TIMEOUT_AFTER_CHARGE mode to create an UNKNOWN attempt.
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-CONCURRENT-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        // Two threads try to resolve the same UNKNOWN attempt at the same time.
        // Thread 1 stands in for a person's decision (which doesn't exist yet; Corrections.charged is the closest write path).
        // Thread 2 stands in for reconciliation resolving the same attempt.
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        AtomicReference<String> personOutcome = new AtomicReference<>("not-run");
        AtomicReference<String> reconOutcome = new AtomicReference<>("not-run");

        Runnable resolveAsPerson = () -> {
            try {
                startLatch.await(5, TimeUnit.SECONDS);
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    corrections.charged(attempt, "ch_person");
                });
                personOutcome.set("returned-normally");
            } catch (Exception e) {
                personOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        Runnable resolveAsReconciliation = () -> {
            try {
                startLatch.await(5, TimeUnit.SECONDS);
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    corrections.charged(attempt, "ch_recon");
                });
                reconOutcome.set("returned-normally");
            } catch (Exception e) {
                reconOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        executor.submit(resolveAsPerson);
        executor.submit(resolveAsReconciliation);

        startLatch.countDown();
        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);

        // Final state is SUCCEEDED either way; which charge_id survives depends on which thread committed last.
        PaymentStatus status = payments.status(reference).orElseThrow();
        assertThat(status.state()).isEqualTo(AttemptState.SUCCEEDED);
        String chargeId = jdbc.queryForObject(
                "SELECT charge_id FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(chargeId).isIn("ch_person", "ch_recon");

        String personResult = personOutcome.get();
        String reconResult = reconOutcome.get();

        // Assert the invariant: exactly one thread succeeds, the other fails with an optimistic locking exception.
        boolean personSucceeded = "returned-normally".equals(personResult);
        boolean reconSucceeded = "returned-normally".equals(reconResult);
        assertThat(personSucceeded || reconSucceeded).as("At least one thread must succeed").isTrue();
        assertThat(personSucceeded && reconSucceeded).as("Both threads cannot succeed (one must fail)").isFalse();

        // The failing thread (if any) must have failed with ObjectOptimisticLockingFailureException.
        if (!personSucceeded) {
            assertThat(personResult).startsWith("ObjectOptimisticLockingFailureException");
        }
        if (!reconSucceeded) {
            assertThat(reconResult).startsWith("ObjectOptimisticLockingFailureException");
        }
    }

    /**
     * Deterministic order 1: person resolves first, then reconciliation tries. The second resolver gets a clean exception (state transition refused).
     */
    @Test
    void personFirstThenReconciliationIsRefused() {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-PERSON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        // Person resolves first.
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
            corrections.charged(attempt, "ch_person");
        });

        // Reconciliation tries second: should fail cleanly because state is already SUCCEEDED.
        assertThatThrownBy(() -> {
            transactions.executeWithoutResult(tx -> {
                PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                corrections.charged(attempt, "ch_recon");
            });
        }).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("RESOLVED_CHARGED is not allowed");

        // Final state: SUCCEEDED with person's charge_id.
        PaymentStatus status = payments.status(reference).orElseThrow();
        assertThat(status.state()).isEqualTo(AttemptState.SUCCEEDED);
        String chargeId = jdbc.queryForObject(
                "SELECT charge_id FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(chargeId).isEqualTo("ch_person");
    }

    /**
     * Deterministic order 2: reconciliation resolves first, then person tries. The second resolver gets a clean exception (state transition refused).
     */
    @Test
    void reconciliationFirstThenPersonIsRefused() {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-RECON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        // Reconciliation resolves first.
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
            corrections.charged(attempt, "ch_recon");
        });

        // Person tries second: should fail cleanly because state is already SUCCEEDED.
        assertThatThrownBy(() -> {
            transactions.executeWithoutResult(tx -> {
                PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                corrections.charged(attempt, "ch_person");
            });
        }).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("RESOLVED_CHARGED is not allowed");

        // Final state: SUCCEEDED with reconciliation's charge_id.
        PaymentStatus status = payments.status(reference).orElseThrow();
        assertThat(status.state()).isEqualTo(AttemptState.SUCCEEDED);
        String chargeId = jdbc.queryForObject(
                "SELECT charge_id FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(chargeId).isEqualTo("ch_recon");
    }
}