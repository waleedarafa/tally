package com.tally.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.tally.payment.AttemptState;
import com.tally.payment.PaymentStatus;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spike S-1 (Slice 6 brief): the race in rule 4 — Reconciliation resolves an UNKNOWN attempt while a person's decision commits. With today's locking, does exactly one win, and does the loser fail cleanly?
 *
 * <p>The person's decision endpoint does not exist yet (Slice 6 PR-2 will add it), so these tests use stand-ins with the shape of the real command: for "charged", {@link Corrections#charged(PaymentAttempt, String)}; for "not charged" (decision 1A, UNKNOWN to TECHNICAL_FAILURE), a test-only write that requires UNKNOWN and then sets TECHNICAL_FAILURE over JDBC, because neither the endpoint nor the transition exists yet.</p>
 *
 * <p><b>Observed results:</b></p>
 * <ul>
 *   <li>{@link #concurrentResolutionsHaveExactlyOneWinnerAndTheLoserGetsAnOptimisticLockFailure()}: charged against charged, forced so that both read before either writes: exactly one wins; the loser fails with {@code ObjectOptimisticLockingFailureException} from the CollectionRequest row's {@code @Version}. The attempt row itself has no version.</li>
 *   <li>{@link #personFirstThenReconciliationIsRefused()} and {@link #reconciliationFirstThenPersonIsRefused()}: charged against charged, sequentially: the second resolver fails with {@code IllegalStateException} ("RESOLVED_CHARGED is not allowed").</li>
 *   <li>{@link #personNotChargedAfterReconciliationChargedIsRefused()} and {@link #reconciliationChargedAfterPersonNotChargedIsRefused()}: charged against NOT charged, sequentially: the second writer refuses cleanly (the person's guard finds SUCCEEDED; the transition table has no TECHNICAL_FAILURE to RESOLVED_CHARGED).</li>
 *   <li>{@link #bothCommitAndLaterWriteWinsGapWhenReconciliationCommitsFirst()} and {@link #bothCommitAndLaterWriteWinsGapWhenPersonCommitsFirst()}: GAP (finding 1) — charged against NOT charged, concurrent, forced so that both read UNKNOWN before either writes. Both commit, no exception: the later write decides the attempt's state. When the person commits last, the attempt ends TECHNICAL_FAILURE although PaymentSucceeded has gone out and the request is SUCCEEDED, so a new attempt would be queued for a charge that went through (double charge, D2). Nothing protects the attempt row: it has no {@code @Version}, and under 1A settle bumps nothing on the request.</li>
 *   <li>{@link #rowLockDecidesTheRaceDemonstrationWhenReconciliationArrivesFirst()} and {@link #rowLockDecidesTheRaceDemonstrationWhenPersonArrivesFirst()}: DEMONSTRATION of a possible remedy, not today's behaviour: when both paths first take {@code SELECT ... FOR UPDATE} on the attempt row and then re-check its state, exactly one proceeds in either arrival order and the other sees the changed state and is refused cleanly. Test-only evidence that a row lock both paths take can decide this race; no production code changes here.</li>
 * </ul>
 */
class SpikeS1RacePersonVsReconciliationIT extends AbstractReconcilingTest {

    static class Captured {
        final List<PaymentSucceeded> succeeded = new CopyOnWriteArrayList<>();

        @EventListener
        void on(PaymentSucceeded event) {
            succeeded.add(event);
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

    // ------------------------------------------------------------------
    // Finding 3: charged against charged, made deterministic.
    // ------------------------------------------------------------------

    /**
     * True concurrency: two threads resolve the same UNKNOWN attempt at the same time. A barrier inside both transactions forces both to read the attempt (UNKNOWN) before either writes, so the outcome is pinned: exactly one returns normally; the other fails with {@code ObjectOptimisticLockingFailureException} from the CollectionRequest row's {@code @Version}. Which thread wins is non-deterministic.
     */
    @Test
    void concurrentResolutionsHaveExactlyOneWinnerAndTheLoserGetsAnOptimisticLockFailure() throws Exception {
        // Use TIMEOUT_AFTER_CHARGE mode to create an UNKNOWN attempt.
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-CONCURRENT-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        // Deterministic (finding 3): the barrier inside both transactions forces both threads to read the attempt
        // before either writes. Without it one thread could finish entirely before the other starts, and the loser
        // would get IllegalStateException instead of the optimistic-lock failure this test pins.
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        AtomicReference<String> personOutcome = new AtomicReference<>("not-run");
        AtomicReference<String> reconOutcome = new AtomicReference<>("not-run");

        Runnable resolveAsPerson = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    awaitAtBarrier(bothHaveRead); // both have read UNKNOWN before either writes
                    corrections.charged(attempt, "ch_person");
                });
                personOutcome.set("returned-normally");
            } catch (Exception e) {
                personOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        Runnable resolveAsReconciliation = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    awaitAtBarrier(bothHaveRead); // both have read UNKNOWN before either writes
                    corrections.charged(attempt, "ch_recon");
                });
                reconOutcome.set("returned-normally");
            } catch (Exception e) {
                reconOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        executor.submit(resolveAsPerson);
        executor.submit(resolveAsReconciliation);
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as("both threads finished").isTrue();

        // Final state is SUCCEEDED either way; which charge_id survives depends on which thread committed last.
        PaymentStatus status = payments.status(reference).orElseThrow();
        assertThat(status.state()).isEqualTo(AttemptState.SUCCEEDED);
        String chargeId = jdbc.queryForObject(
                "SELECT charge_id FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(chargeId).isIn("ch_person", "ch_recon");

        // Exactly one wins; the loser fails with ObjectOptimisticLockingFailureException from the request's @Version.
        boolean personWon = "returned-normally".equals(personOutcome.get());
        boolean reconWon = "returned-normally".equals(reconOutcome.get());
        assertThat(personWon || reconWon).as("exactly one thread wins").isTrue();
        assertThat(personWon && reconWon).as("both threads cannot succeed (one must fail)").isFalse();
        String loser = personWon ? reconOutcome.get() : personOutcome.get();
        assertThat(loser).startsWith("ObjectOptimisticLockingFailureException");
    }

    /** Waits at the barrier with a timeout, so a thread waiting there cannot hang the test forever. */
    private static void awaitAtBarrier(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted at the barrier", e);
        } catch (Exception e) {
            // Timeout or broken barrier: fail this thread's outcome clearly instead of hanging.
            throw new IllegalStateException("barrier failed: " + e, e);
        }
    }

    /** Waits on a latch with a timeout, so a thread waiting there cannot hang the test forever. */
    private static void awaitLatch(CountDownLatch latch, String what) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for " + what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for " + what, e);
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

    // ------------------------------------------------------------------
    // Finding 1: charged against NOT charged (decision 1A), the race that matters.
    // ------------------------------------------------------------------

    /**
     * Test-only stand-in for the person's "not charged" command (decision 1A), which does not exist yet: in its transaction it reads the latest attempt and requires UNKNOWN, like a real command would, then writes TECHNICAL_FAILURE over JDBC. The collection request row is deliberately untouched: under 1A settle leaves it OPEN, so touching it would be a no-op that hides the gap this spike pins.
     */
    private void personRecordsNotCharged(String reference) {
        transactions.executeWithoutResult(tx -> {
            PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
            if (attempt.state() != AttemptState.UNKNOWN) {
                throw new IllegalStateException("person's command requires UNKNOWN, found " + attempt.state());
            }
            // The request row is untouched: under decision 1A the request stays OPEN and settle would change nothing.
            jdbc.update("UPDATE payment.payment_attempt SET state = 'TECHNICAL_FAILURE', updated_at = ? WHERE id = ?",
                    java.sql.Timestamp.from(clock.instant()), attempt.id());
        });
    }

    /**
     * Sequential, reconciliation first: it records CHARGED (SUCCEEDED), so the person's stand-in refuses — its guard requires UNKNOWN and finds SUCCEEDED. Clean refusal; nothing is overwritten.
     */
    @Test
    void personNotChargedAfterReconciliationChargedIsRefused() {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-SEQ-RECON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        transactions.executeWithoutResult(tx -> {
            PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
            corrections.charged(attempt, "ch_recon");
        });

        assertThatThrownBy(() -> personRecordsNotCharged(reference))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("person's command requires UNKNOWN, found SUCCEEDED");

        // Nothing is overwritten: the attempt stays SUCCEEDED with reconciliation's charge id.
        String state = jdbc.queryForObject(
                "SELECT state FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(state).isEqualTo("SUCCEEDED");
        String chargeId = jdbc.queryForObject(
                "SELECT charge_id FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(chargeId).isEqualTo("ch_recon");
    }

    /**
     * Sequential, person first: it records NOT CHARGED (TECHNICAL_FAILURE), so {@link Corrections#charged(PaymentAttempt, String)} refuses — the transition table has no TECHNICAL_FAILURE to RESOLVED_CHARGED. Clean refusal; nothing is overwritten.
     */
    @Test
    void reconciliationChargedAfterPersonNotChargedIsRefused() {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-SEQ-PERSON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        personRecordsNotCharged(reference);

        assertThatThrownBy(() -> {
            transactions.executeWithoutResult(tx -> {
                PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                corrections.charged(attempt, "ch_recon");
            });
        }).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("RESOLVED_CHARGED is not allowed");

        // Nothing is overwritten: the attempt stays TECHNICAL_FAILURE and the request stays OPEN.
        String state = jdbc.queryForObject(
                "SELECT state FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(state).isEqualTo("TECHNICAL_FAILURE");
        String outcome = jdbc.queryForObject(
                "SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).isEqualTo("OPEN");
    }

    /**
     * GAP (finding 1), concurrent: reconciliation records CHARGED while the person records NOT CHARGED, forced so that both read UNKNOWN before either writes, and reconciliation commits first. Both commit — no exception: the person's write lands last and decides the attempt's state. The final attempt is TECHNICAL_FAILURE although PaymentSucceeded has gone out and the request is SUCCEEDED, so a new attempt would be queued for a charge that went through (double charge, D2). Nothing protects the attempt row: it has no {@code @Version}, and under 1A settle bumps nothing on the request.
     */
    @Test
    void bothCommitAndLaterWriteWinsGapWhenReconciliationCommitsFirst() throws Exception {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-GAP-RECON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        CountDownLatch reconCommitted = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicReference<String> personOutcome = new AtomicReference<>("not-run");
        AtomicReference<String> reconOutcome = new AtomicReference<>("not-run");

        Runnable resolveAsReconciliation = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    awaitAtBarrier(bothHaveRead); // both have read UNKNOWN before either writes
                    corrections.charged(attempt, "ch_recon");
                });                                  // commits here
                reconCommitted.countDown();          // the person may now write, and will land last
                reconOutcome.set("returned-normally");
            } catch (Exception e) {
                reconOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        Runnable recordAsPerson = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    awaitAtBarrier(bothHaveRead); // both have read UNKNOWN before either writes
                    awaitLatch(reconCommitted, "reconciliation to commit");
                    // The request row is untouched: under decision 1A the request stays OPEN and settle would change nothing.
                    jdbc.update("UPDATE payment.payment_attempt SET state = 'TECHNICAL_FAILURE', updated_at = ? WHERE id = ?",
                            java.sql.Timestamp.from(clock.instant()), attempt.id());
                });                                  // commits here, overwriting SUCCEEDED
                personOutcome.set("returned-normally");
            } catch (Exception e) {
                personOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        executor.submit(resolveAsReconciliation);
        executor.submit(recordAsPerson);
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as("both threads finished").isTrue();

        // The gap: both commit, no exception. The later write (the person's) decides the attempt's state.
        assertThat(reconOutcome.get()).isEqualTo("returned-normally");
        assertThat(personOutcome.get()).isEqualTo("returned-normally");

        String state = jdbc.queryForObject(
                "SELECT state FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(state).as("the later write wins: the attempt ends TECHNICAL_FAILURE").isEqualTo("TECHNICAL_FAILURE");
        String outcome = jdbc.queryForObject(
                "SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).as("the request was settled by reconciliation").isEqualTo("SUCCEEDED");

        // And PaymentSucceeded has gone out anyway: a new attempt would be queued for a charge that went through (D2).
        await().atMost(Duration.ofSeconds(10)).until(() -> succeededFor(reference).size() == 1);
    }

    /**
     * GAP (finding 1), concurrent, the other order: reconciliation records CHARGED while the person records NOT CHARGED, forced so that both read UNKNOWN before either writes, and the person commits first. Both commit — no exception: reconciliation's stale write lands last and decides. The final attempt is SUCCEEDED with the request SUCCEEDED and a PaymentSucceeded published; the person's decision was silently overwritten. Nothing protects the attempt row: it has no {@code @Version}, so reconciliation's UPDATE matches regardless of what landed in between.
     */
    @Test
    void bothCommitAndLaterWriteWinsGapWhenPersonCommitsFirst() throws Exception {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-GAP-PERSON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        CountDownLatch personCommitted = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicReference<String> personOutcome = new AtomicReference<>("not-run");
        AtomicReference<String> reconOutcome = new AtomicReference<>("not-run");

        Runnable recordAsPerson = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    awaitAtBarrier(bothHaveRead); // both have read UNKNOWN before either writes
                    // The request row is untouched: under decision 1A the request stays OPEN and settle would change nothing.
                    jdbc.update("UPDATE payment.payment_attempt SET state = 'TECHNICAL_FAILURE', updated_at = ? WHERE id = ?",
                            java.sql.Timestamp.from(clock.instant()), attempt.id());
                });                                  // commits here
                personCommitted.countDown();         // reconciliation may now write, and will land last
                personOutcome.set("returned-normally");
            } catch (Exception e) {
                personOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        Runnable resolveAsReconciliation = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    PaymentAttempt attempt = attempts.latestFor(reference).orElseThrow();
                    awaitAtBarrier(bothHaveRead); // both have read UNKNOWN before either writes
                    awaitLatch(personCommitted, "the person to commit");
                    corrections.charged(attempt, "ch_recon"); // stale in-memory UNKNOWN: overwrites TECHNICAL_FAILURE
                });                                  // commits here
                reconOutcome.set("returned-normally");
            } catch (Exception e) {
                reconOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        executor.submit(recordAsPerson);
        executor.submit(resolveAsReconciliation);
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as("both threads finished").isTrue();

        // The gap: both commit, no exception. The later write (reconciliation's) decides the attempt's state.
        assertThat(personOutcome.get()).isEqualTo("returned-normally");
        assertThat(reconOutcome.get()).isEqualTo("returned-normally");

        String state = jdbc.queryForObject(
                "SELECT state FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(state).as("the later write wins: the attempt ends SUCCEEDED").isEqualTo("SUCCEEDED");
        String outcome = jdbc.queryForObject(
                "SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).as("the request was settled by reconciliation").isEqualTo("SUCCEEDED");

        // PaymentSucceeded has gone out with reconciliation's charge id; the person's decision is silently overwritten.
        await().atMost(Duration.ofSeconds(10)).until(() -> succeededFor(reference).size() == 1);
    }

    // ------------------------------------------------------------------
    // Finding 1, remedy: a row lock both paths take DOES decide the race.
    // Demonstration only — test-only code, not today's behaviour.
    // ------------------------------------------------------------------

    /**
     * DEMONSTRATION of a possible remedy, NOT today's behaviour (finding 1): when both paths first take {@code SELECT ... FOR UPDATE} on the attempt row and then re-check its state, exactly one proceeds in either arrival order and the other sees the changed state and is refused cleanly. Here reconciliation arrives first: it records CHARGED; the person's locking read finds SUCCEEDED and refuses with IllegalStateException. Test-only evidence that a row lock both paths take can decide this race; no production code changes here.
     */
    @Test
    void rowLockDecidesTheRaceDemonstrationWhenReconciliationArrivesFirst() throws Exception {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-ROWLOCK-RECON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        CountDownLatch reconAtItsLock = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicReference<String> personOutcome = new AtomicReference<>("not-run");
        AtomicReference<String> reconOutcome = new AtomicReference<>("not-run");

        Runnable resolveAsReconciliation = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    // The first statement in the transaction: lock the attempt row.
                    String state = jdbc.queryForObject(
                            "SELECT state FROM payment.payment_attempt WHERE reference = ? FOR UPDATE",
                            String.class, reference);
                    reconAtItsLock.countDown(); // the person may now arrive at its own locking read and will block on this row's lock
                    if (!"UNKNOWN".equals(state)) {
                        throw new IllegalStateException("row lock showed " + state + ": refused cleanly");
                    }
                    corrections.charged(attempts.latestFor(reference).orElseThrow(), "ch_recon");
                });                                  // commits here, releasing the lock
                reconOutcome.set("returned-normally");
            } catch (Exception e) {
                reconOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        Runnable recordAsPerson = () -> {
            try {
                if (!reconAtItsLock.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for reconciliation to reach its lock");
                }
                transactions.executeWithoutResult(tx -> {
                    // The first statement in the transaction: lock the attempt row. Blocks until reconciliation commits.
                    String state = jdbc.queryForObject(
                            "SELECT state FROM payment.payment_attempt WHERE reference = ? FOR UPDATE",
                            String.class, reference);
                    if (!"UNKNOWN".equals(state)) {
                        throw new IllegalStateException("row lock showed " + state + ": refused cleanly");
                    }
                    personRecordsNotCharged(reference); // joins this transaction (REQUIRED): re-checks under the lock, then writes
                });
                personOutcome.set("returned-normally");
            } catch (Exception e) {
                personOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        executor.submit(resolveAsReconciliation);
        executor.submit(recordAsPerson);
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as("both threads finished").isTrue();

        // Exactly one proceeds; the other sees the changed state and is refused cleanly.
        boolean reconWon = "returned-normally".equals(reconOutcome.get());
        assertThat(reconWon).as("reconciliation arrives first and wins").isTrue();
        assertThat(personOutcome.get()).startsWith("IllegalStateException");
        assertThat(personOutcome.get()).contains("row lock showed SUCCEEDED");

        // The winner's write stands: attempt SUCCEEDED, request settled.
        String state = jdbc.queryForObject(
                "SELECT state FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(state).isEqualTo("SUCCEEDED");
        String outcome = jdbc.queryForObject(
                "SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).isEqualTo("SUCCEEDED");
    }

    /**
     * DEMONSTRATION of a possible remedy, NOT today's behaviour (finding 1): when both paths first take {@code SELECT ... FOR UPDATE} on the attempt row and then re-check its state, exactly one proceeds in either arrival order and the other sees the changed state and is refused cleanly. Here the person arrives first: it records NOT CHARGED (TECHNICAL_FAILURE); reconciliation's locking read finds TECHNICAL_FAILURE and refuses with IllegalStateException — no stale overwrite. Test-only evidence that a row lock both paths take can decide this race; no production code changes here.
     */
    @Test
    void rowLockDecidesTheRaceDemonstrationWhenPersonArrivesFirst() throws Exception {
        FakeProvider.mode("TIMEOUT_AFTER_CHARGE");
        String reference = "SPIKE-S1-ROWLOCK-PERSON-FIRST-" + UUID.randomUUID();
        payments.requestCollection(reference, UUID.randomUUID(), Money.of(999, "USD"), FakeProvider.token());
        awaitAttempt(reference, AttemptState.UNKNOWN, Duration.ofSeconds(15));

        CountDownLatch personAtItsLock = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicReference<String> personOutcome = new AtomicReference<>("not-run");
        AtomicReference<String> reconOutcome = new AtomicReference<>("not-run");

        Runnable recordAsPerson = () -> {
            try {
                transactions.executeWithoutResult(tx -> {
                    // The first statement in the transaction: lock the attempt row.
                    String state = jdbc.queryForObject(
                            "SELECT state FROM payment.payment_attempt WHERE reference = ? FOR UPDATE",
                            String.class, reference);
                    personAtItsLock.countDown(); // reconciliation may now arrive at its own locking read and will block on this row's lock
                    if (!"UNKNOWN".equals(state)) {
                        throw new IllegalStateException("row lock showed " + state + ": refused cleanly");
                    }
                    personRecordsNotCharged(reference); // joins this transaction (REQUIRED): re-checks under the lock, then writes
                });                                  // commits here, releasing the lock
                personOutcome.set("returned-normally");
            } catch (Exception e) {
                personOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        Runnable resolveAsReconciliation = () -> {
            try {
                if (!personAtItsLock.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for the person to reach its lock");
                }
                transactions.executeWithoutResult(tx -> {
                    // The first statement in the transaction: lock the attempt row. Blocks until the person commits.
                    String state = jdbc.queryForObject(
                            "SELECT state FROM payment.payment_attempt WHERE reference = ? FOR UPDATE",
                            String.class, reference);
                    if (!"UNKNOWN".equals(state)) {
                        throw new IllegalStateException("row lock showed " + state + ": refused cleanly");
                    }
                    corrections.charged(attempts.latestFor(reference).orElseThrow(), "ch_recon");
                });
                reconOutcome.set("returned-normally");
            } catch (Exception e) {
                reconOutcome.set(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        };

        executor.submit(recordAsPerson);
        executor.submit(resolveAsReconciliation);
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).as("both threads finished").isTrue();

        // Exactly one proceeds; the other sees the changed state and is refused cleanly.
        boolean personWon = "returned-normally".equals(personOutcome.get());
        assertThat(personWon).as("the person arrives first and wins").isTrue();
        assertThat(reconOutcome.get()).startsWith("IllegalStateException");
        assertThat(reconOutcome.get()).contains("row lock showed TECHNICAL_FAILURE");

        // The winner's write stands: attempt TECHNICAL_FAILURE, request untouched (OPEN) — no stale overwrite happened.
        String state = jdbc.queryForObject(
                "SELECT state FROM payment.payment_attempt WHERE reference = ?", String.class, reference);
        assertThat(state).isEqualTo("TECHNICAL_FAILURE");
        String outcome = jdbc.queryForObject(
                "SELECT outcome FROM payment.collection_request WHERE reference = ?", String.class, reference);
        assertThat(outcome).as("nobody settled the request: reconciliation refused cleanly").isEqualTo("OPEN");
    }

    private List<PaymentSucceeded> succeededFor(String reference) {
        return captured.succeeded.stream().filter(event -> event.reference().equals(reference)).toList();
    }
}