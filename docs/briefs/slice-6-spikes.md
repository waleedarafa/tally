# Slice 6 spikes: findings

Three spikes from `docs/briefs/slice-6.md`, before PR-2. S-1 and S-2 are integration tests in `tally/src/test/java/com/tally/payment/application/` (acceptance stage, real Spring context and database); each pins what it found, so a change to that behaviour fails the build. S-3 is a reading of Kill Bill's code at commit 66ad031, with pinned citations; anything not read in the code is marked "inference".

Both test spikes stand in for the person's decision endpoint, which does not exist yet (PR-2 adds it): `Corrections.charged(PaymentAttempt, String)` is the closest existing write path that resolves an attempt as charged. The tests assert what today's code really does, including where that is unwelcome; they pass by design.

| Spike | Question | Answer | Pinned by |
|---|---|---|---|
| S-1 | Does exactly one win when reconciliation and a person resolve the same UNKNOWN attempt at once? | **Yes.** The existing locks DO decide the race: under true concurrency exactly one thread returns normally, the loser fails with `ObjectOptimisticLockingFailureException` from the version-checked `CollectionRequest` row. Sequentially in either order, the second resolver is refused cleanly (`IllegalStateException`). The brief's stop condition for S-1 is **not triggered** | `SpikeS1RacePersonVsReconciliationIT` (3 tests) |
| S-2 | Is a person's decision on an earlier attempt allowed, and what does Invoicing see? | **Allowed but redundant.** The transition table permits DECLINED → SUCCEEDED via `RESOLVED_CHARGED`, the correction persists, no new attempt appears, and the collection request stays settled by the later attempt. Invoicing receives a second `PaymentSucceeded` for the same reference but pays the invoice only once | `SpikeS2DecisionOnEarlierAttemptIT` (3 tests) |
| S-3 | How does Kill Bill's "fix payment state" endpoint work, and what does it record? | **A blunt, unvalidated overwrite.** Direct DB write of transaction and payment state, no transition validation, no app-level lock on the write path; recorded via audit rows (`@Audited`) and `updated_by`/`updated_date` from call-context headers, plus bus events in the same transaction. No permission check found in this repo | Kill Bill `killbill` at 66ad031, read in the code (§S-3) |

## S-1. The race between a person and reconciliation

> "The race in rule 4: reconciliation resolves an UNKNOWN attempt while a person's decision commits. With today's locking, does exactly one win, and does the loser fail cleanly? Show it with a test that forces both orders" (`docs/briefs/slice-6.md`)

**Finding:** the existing locks DO decide the race — exactly one winner, and the loser fails. The brief's stop condition ("S-1 shows that the race in rule 4 cannot be decided by the existing locks") is therefore not triggered.

### Findings

| # | Finding | Evidence (test method) |
|---|---|---|
| 1 | Under true concurrency — two threads resolving the same UNKNOWN attempt at the same time — exactly one thread returns normally and the other fails with `ObjectOptimisticLockingFailureException`. Which thread wins is non-deterministic; the final state is SUCCEEDED either way and carries the winner's charge id — the loser's transaction fails and rolls back, so exactly one of the two threads' charge ids survives (the test asserts `charge_id` is one of them) | `concurrentResolutionsHaveExactlyOneWinnerAndTheLoserGetsAnOptimisticLockFailure` |
| 2 | The loser's failure is raised on the `CollectionRequest` row, which carries the `@Version`; the `PaymentAttempt` row itself has no version column. It is an infrastructure exception, not a domain one — an honest caveat of today's design | same test; Javadoc caveat in `SpikeS1RacePersonVsReconciliationIT` |
| 3 | Sequentially, in either order (person first, or reconciliation first), the second resolver fails cleanly: `IllegalStateException`, "RESOLVED_CHARGED is not allowed". The final state keeps the first writer's charge id | `personFirstThenReconciliationIsRefused`; `reconciliationFirstThenPersonIsRefused` |

## S-2. A decision on an attempt that is not the latest

> "What `Corrections` and the collection request do when the person decides SUCCEEDED for an attempt that is not the latest of its reference (ADR-026's 'an earlier attempt learns nothing from the lookup'). Is the decision allowed, and what does Invoicing see?" (`docs/briefs/slice-6.md`)

**Finding:** a decision on an earlier attempt is allowed but redundant — the collection request and Invoicing are already settled by the later attempt's success, and neither reacts twice.

### Findings

| # | Finding | Evidence (test method) |
|---|---|---|
| 1 | The decision is allowed and persists: the transition table permits DECLINED → SUCCEEDED via `RESOLVED_CHARGED`, and the first attempt carries the person's charge id. The collection request's outcome stays SUCCEEDED — it was already settled by the second attempt, and `settle` changes nothing when the outcome is unchanged | `decisionOnEarlierAttemptIsAllowedButRedundant` |
| 2 | Deciding does not trigger another retry: after a real correction of the earlier attempt, the reference still has exactly two attempts (the count before equals the count after) | `decisionOnEarlierAttemptDoesNotCreateNewAttempt` |
| 3 | With a real invoice behind the reference, Invoicing receives a second `PaymentSucceeded` for the same reference — the person's, carrying their charge id — but changes nothing: the invoice is already PAID, so `Invoice.paid()` returns false and no duplicate `InvoicePaid` is published (exactly one `InvoicePaid`, status stays PAID) | `invoicingSeesASecondSuccessButPaysTheInvoiceOnlyOnce` |

## S-3. Kill Bill's "fix payment state" endpoint

> "Kill Bill: how an administrator fixes a payment's state (its 'fix payment state' endpoint), and what it records. Path:line citations; mark anything not read in the code as 'inference'" (`docs/briefs/slice-6.md`)

Source: github.com/killbill/killbill at commit 66ad03152702c821b36693c3c92d06f3947618ca (shallow clone read on 4 December 2026). Every citation below is marked **read** (seen in the code) or **inference**.

### Findings

| # | Finding | Citations |
|---|---|---|
| 1 | The endpoint is `PUT /1.0/kb/admin/payments/{paymentId}/transactions/{paymentTransactionId}`. No permission check found in this repo for it: no `@Permissions` annotation on `AdminResource` (only a Swagger tag "will require special privileges"); the Shiro-based interceptor that exists is annotation-driven and `AdminResource` carries none | AdminResource.java:250-257, :108; JaxRsResource.java:162-163, :23-27 (read); AdminResource.java:107-110, :109 (read); PermissionAnnotationMethodInterceptor wired in KillBillShiroAopModule.java:64 (read). **Inference:** enforcement happens outside this codebase (deployment/proxy level) |
| 2 | Inputs: path params `paymentId`, `paymentTransactionId`; JSON body `AdminPaymentJson` with three nullable string fields (`transactionStatus`, `currentPaymentStateName`, `lastSuccessPaymentState`); headers `X-Killbill-CreatedBy`, `X-Killbill-Reason`, `X-Killbill-Comment`, packed into the CallContext. The resource always calls `TransactionStatus.valueOf(json.getTransactionStatus())`, so via HTTP a missing or invalid `transactionStatus` throws before reaching the API (observed code; HTTP mapping not read). A transaction absent among the payment's transactions stays null and is dereferenced unconditionally downstream — no explicit not-found check observed | AdminResource.java:257-258, :260-262, :265, :267-271, :273 (read); AdminPaymentJson.java:24-36 (read); JaxRsResource.java:47-49 (read); DefaultAdminPaymentApi.java:97, :115 (read) |
| 3 | The fix is a direct DB overwrite of the transaction row and payment state name (`processPaymentInfoPlugin` → `updatePaymentAndTransactionOnCompletion`). No transition validation on this path: any `TransactionStatus` is accepted and `lastSuccessPaymentState` is force-overridden; the state machine config only supplies default state names when inputs are null. **The admin path bypasses the payment state machine's transition rules** | DefaultAdminPaymentApi.java:111-129, :128 (read); PaymentAutomatonDAOHelper.java:166-231, :199-213 (read); DefaultAdminPaymentApi.java:74-92 (read) |
| 4 | If an attempt exists for that transaction (first match by external key + transaction id), it is completed through `IncompletePaymentAttemptTask.doIteration`; that swallows certain exceptions and the API ignores the boolean, so the endpoint still returns 204 even if attempt completion failed | DefaultAdminPaymentApi.java:131-140, :136-140 (read); IncompletePaymentAttemptTask.java:285-293 (read); AdminResource.java:275 (read) |
| 5 | What it records: audit rows — all three DAO updates are annotated `@Audited(ChangeType.UPDATE)`; who/when via `updated_by`/`updated_date` columns set from the call context on every UPDATE, carrying createdBy/reason/comment as a user token. No dedicated "admin fix" audit record beyond these. Bus events posted inside the same DB transaction (`postFromTransaction`): DefaultPaymentInfoEvent for SUCCESS/PENDING, DefaultPaymentErrorEvent for PAYMENT_FAILURE, DefaultPaymentPluginErrorEvent otherwise | TransactionSqlDao.java:44-45 (read); PaymentSqlDao.java:44, :49, :55 (read); TransactionSqlDao.sql.stg:60-73; PaymentSqlDao.sql.stg:48-67 (read); AdminResource.java:265; DefaultPaymentDao.java:858-860 (read); DefaultPaymentDao.java:800-852 (read) |
| 6 | Plugin/gateway: the state fix itself touches Kill Bill's own tables only — no plugin call in `processPaymentInfoPlugin`/`updatePaymentAndTransactionOnCompletion`. But if an attempt exists, `doIteration` re-runs control-plugin completion under a per-account lock. **Inference:** whether a control plugin calls the gateway is plugin-dependent | DefaultPaymentDao.java:430-467 (read); IncompletePaymentAttemptTask.java:283; CompletionControlOperation.java:72 → OperationCallbackBase.java:61-75 (read) |
| 7 | Concurrency protection: on the direct-write path there is no app-level lock — SQL is `where id = :id` plus tenant check, no version column or optimistic lock; only the enclosing DB transaction serializes writers. Two concurrent admin fixes (or an admin fix racing the janitor) are last writer wins. The attempt-completion path takes a per-account global lock inside `completeRun` | TransactionSqlDao.sql.stg:60-73; PaymentSqlDao.sql.stg:48-67 (read); OperationCallbackBase.java:61-75 (read); IncompletePaymentAttemptTask.java:211 (read) |

**Relevance to Tally:** Kill Bill's admin fix is a blunt, unvalidated overwrite with audit rows and bus events but no transition table and no optimistic locking on the write path — unlike Tally's version-checked `CollectionRequest`/`@Version` approach (S-1 finding). It also shows Kill Bill treats "fix state" as an operator action recorded via user token and audit, not as a domain transition.

## What this means for PR-1 to PR-6

- **PR-1 (docs):** the brief's S-1 stop condition is not triggered — the tests show the existing locks decide the race — so decisions 1A, 2A and 3C stand as confirmed and PR-1 adopts the brief without reopening them.
- **PR-2 (person's decision on an unknown attempt):** build on today's locking: exactly one winner under a race, the loser failing with `ObjectOptimisticLockingFailureException` from the version-checked `CollectionRequest` row (S-1). The endpoint must turn that failure into the clean answer AT-35 expects (409, nothing changed); do not assume `PaymentAttempt` has its own version column — it does not. And a decision on a non-latest attempt is allowed and harmless downstream (S-2): no new guard is needed to prevent double payment, because Invoicing pays the invoice only once.
- **PR-3 (settlement mismatch):** these spikes tested the UNKNOWN-attempt path only; nothing follows directly for PR-3 beyond the race handling PR-2 needs. It proceeds per the brief.
- **PR-4 (refund recording):** no direct consequence from these findings.
- **PR-5 (runbooks, metrics, alerts):** the runbook for an unknown payment past its key window can state what happens when a person and reconciliation decide at once — one winner, the other refused — as pinned by S-1's tests, instead of leaving it open; and that deciding an earlier attempt is redundant but safe (S-2).
- **PR-6 (report):** record that S-1's stop condition was not triggered, with the three test names. The report can contrast Tally's decision endpoints with Kill Bill's admin fix using S-3's citations: Tally resolves through a transition table and a version-checked `CollectionRequest`; Kill Bill's endpoint overwrites state directly, bypassing the state machine, with no app-level lock on its write path.

## Stop-and-ask items

None triggered by PR-0:

- The brief's S-1 stop condition ("S-1 shows that the race in rule 4 cannot be decided by the existing locks") is **not** triggered: `concurrentResolutionsHaveExactlyOneWinnerAndTheLoserGetsAnOptimisticLockFailure`, `personFirstThenReconciliationIsRefused` and `reconciliationFirstThenPersonIsRefused` show exactly one winner, with the loser failing.
- No decision record was changed or new choice made: PR-0 adds tests and this document only — no production code, no module graph (`tally/src/test/resources/architecture/module-dependencies.txt`), no `contracts/access-facts/v1/`, no migration touched.
- No transition beyond the two allowed ones was added to `PaymentAttempt`: the spikes exercise the existing UNKNOWN → SUCCEEDED path via `Corrections.charged` as a stand-in for the person's decision endpoint; nothing else was needed or exercised.
