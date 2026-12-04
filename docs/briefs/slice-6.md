# Slice 6 brief: the payment back office

Status of this brief: **confirmed**. The user chose the three recommended options on 4 December 2026, on pull request 102: decision 1, option A; decision 2, option A; decision 3, option C.

## Goal

Today three things that move money are done by changing Tally's database by hand:

1. **A payment that stays UNKNOWN past its key window.** An operator checks the provider's dashboard. Then, as `unknown-payment-past-key-window.md` says, "the billing team makes the change in the database by hand". That skips the attempt's transition table (ADR-018), publishes no event, and leaves no record of who decided.
2. **A settlement mismatch.** `settlement-mismatch.md` closes it with `UPDATE payment.settlement_mismatch SET resolved_at = now()`, with no record of what was decided.
3. **A refund due after an upgrade (ADR-062).** The refund is made in the provider's dashboard, and `upgrade-refund-due.md` records it with an `UPDATE` on `invoicing.upgrade_intent`.

When this slice is done:

- A person with the staff scope records each of these decisions over the back-office API, with an `Idempotency-Key`. The decision goes through the aggregate, so the transition table, the events and the guards apply as for any other outcome.
- Each decision stores who made it (the token's subject), when, and why. That record stays in Tally's database.
- The three runbooks name the command, not SQL.
- Decision 022 (a recorded success that proves false) is built as decision 3, option C: a person records what the provider says, and nothing changes in Invoicing or Access.

## Why this slice comes next

- **D-27 is "required before production"** (Design Record; topic tracker). It is the last of the four such items that is not built: settlement reconciliation (021), authentication (032, Slice 4) and the destructive-migration check (E-06) are checked.
- **WAR-50 depended on staff authentication** ("who decided"). Slice 5 built the first staff scope, `billing:admin` (ADR-053). Nothing blocks it now.
- **The Slice 5 report** suggests a refund command (§4.3, 2), and leaves a refund due recorded by SQL (§4.1).

## Read first

1. `docs/architecture/v2/README.md`: rows 013, 018, 019, 021, 022, 026, 027, 032, 053, 057, 061 and 062.
2. Linear: WAR-50 (the command) and WAR-68 (decision 022).
3. `docs/runbooks/unknown-payment-past-key-window.md`, `settlement-mismatch.md` and `upgrade-refund-due.md`: the three steps done by hand today.
4. `docs/architecture/v2/design.md` §5 (the attempt's states and transitions) and §8 (the REST contract).
5. `fake-provider/CONTRACT.md` §7: refunds and chargebacks are not modelled.
6. killbill-wiki: how Kill Bill lets an administrator fix a payment's state. Compare, do not copy.

## What exists today (checked against `main` at 1f2efe6)

- **`PaymentAttempt`** has a transition table (ADR-018).
  - UNKNOWN leaves only by `RESOLVED_CHARGED` (to SUCCEEDED) or `RESOLVED_DECLINED` (to DECLINED). Reconciliation produces both from the provider's record (ADR-026).
  - `DECLINED → SUCCEEDED` is kept for a provider's false decline (FR-018).
  - TECHNICAL_FAILURE is reached only from SENT. It publishes no event, and the request is retried as a new attempt.
- **`Corrections`** publishes `PaymentSucceeded` or `PaymentFailed` for a resolved attempt and settles its collection request. Every correction increments `tally.payment.outcome_corrected{from,to}`.
- **`FailureReason`** is `SOFT`, `HARD` or `UNKNOWN`. Only a decline starts Collections (rule 9).
- **Settlement reconciliation** (proposed 021) writes `payment.settlement_mismatch` rows of four kinds: `CHARGED_NOT_RECORDED`, `AMOUNT_DIFFERS`, `RECORDED_NOT_SETTLED` and `UNKNOWN_NOT_SETTLED`. A row has `resolved_at` and nothing else about the decision.
- **Upgrade intents** (ADR-062) have `closed_reason = 'REFUND_DUE'` and `refund_recorded_at`. `UpgradeRefundDue` alerts until the column is set.
- **Staff authentication** (ADR-053): `/v1/admin/**` requires `SCOPE_billing:admin`. The token's subject is the staff user and the caller's key scope. The flags admin API is the only back-office endpoint, and it logs its actor only in an application log line.
- **`PaymentGateway`** charges, looks up charges by reference, and reads settlement batches. It cannot refund. The fake provider models no refunds (CONTRACT.md §7).
- **Record 022** is proposed: "what happens to an invoice and to access when a recorded success proves false; needs finance". Nothing is built for it. A `RECORDED_NOT_SETTLED` mismatch only raises `SettlementMismatch`.

## The decisions, confirmed by the user on 4 December 2026

The user chose the recommended option of each (#102). The other options stay here with their costs, as the record of what was compared.

### 1. What "the person found no charge" does to an UNKNOWN attempt

The person looks at the dashboard and finds no charge for the reference. Should Tally treat that as a decline, or as a charge that never happened?

| Option | What happens | Cost |
|---|---|---|
| **A. A technical failure (chosen)** | A new transition, UNKNOWN → TECHNICAL_FAILURE, by a person's decision. No event; the collection request is retried as a new attempt with a new key, as after any technical failure (ADR-013) | One more transition in the table. A card that would have been declined is tried once more before Collections sees it |
| B. A decline | UNKNOWN → DECLINED by the existing `RESOLVED_DECLINED`, with reason `SOFT`. `PaymentFailed` is published and Collections opens a case (rule 9) | The household is dunned for a charge Tally failed to make, though nothing says the card was bad |
| C. The person chooses | Two decisions: "declined" (option B) and "not charged" (option A) | Two paths to test and explain. The dashboard rarely says which |

Chosen: **A**. "Not charged" is what the person saw, and only a decline from the bank should start Collections.

### 2. A refund: made by Tally, or recorded by Tally?

| Option | What happens | Cost |
|---|---|---|
| **A. Recorded (chosen for this slice)** | The person refunds in the provider's dashboard, as today. A command records it on the upgrade intent: `refund_recorded_at`, who, and the provider's refund ID. `UpgradeRefundDue` clears | Tally still cannot refund; the dashboard step stays manual |
| B. Made by Tally | `PaymentGateway.refund(chargeId, amount, key)`; a refund attempt with its own states, key and reconciliation; the fake provider learns refunds (rule 12; CONTRACT.md) | A second money-moving path, with its own unknown outcome and key window. It depends on the real provider's API, which WAR-86 has not chosen |

Chosen: **A** now; **B** waits for the real provider (WAR-86).

### 3. Record 022: a recorded success that proves false

Tally recorded SUCCEEDED. The invoice is PAID and the household watches. Then settlement reconciliation raises `RECORDED_NOT_SETTLED`: no batch shows the charge.

| Option | What happens | Cost |
|---|---|---|
| A. Reopen and dun | The person's decision "not charged" turns the attempt DECLINED (a new transition SUCCEEDED → DECLINED). The invoice goes back to unpaid, and Collections opens a case | A new backward transition, and an event `InvoicePaid` consumers must undo. Access may be taken away after the household has watched |
| B. Keep PAID, write off | The invoice stays PAID, the money is written off, and finance is alerted | Revenue lost silently, unless finance acts |
| **C. Hold for a person (chosen)** | No automatic change. The person records what the provider says: "charged after all" (the mismatch closes) or "not charged" (the mismatch closes, and its decision row records it as a loss for finance). Nothing in Invoicing or Access changes | No automatic recovery of the money. Finance decides each case outside Tally |

Chosen: **C**, as the record says "needs finance". It keeps every state forward-only, and it can be extended to A or B once finance answers.

## Rules of the design (not open)

1. **Every decision goes through its aggregate.** The person's decision on an attempt is an event of the attempt's transition table (ADR-018). It is refused if the table does not allow it, and it publishes the same events as an automatic outcome.
2. **Each decision is a row of its own, with a named guard.** Its columns: what was decided, who (the token's subject), when (the injected `Clock`), why (a free text, required) and the evidence (the provider's charge or refund ID, when there is one). One decision per attempt, per mismatch, and per refund due, under a named unique constraint (rule 11).
3. **Over REST, with an `Idempotency-Key`** (rule 13; ADR-019, ADR-027), scoped to the caller. The decision endpoints live under `/v1/admin/`, need `SCOPE_billing:admin` (ADR-053), and are in `openapi.yaml`.
4. **A decision races the automatic path, and one of them wins.** Reconciliation may resolve the same attempt while a person decides. The attempt's optimistic lock (or row lock) decides which commits first. The loser is told so: a person who lost gets 409 `/problems/concurrent-change`, with nothing changed (Slice 3). Never check-then-act (rule 7).
5. **A decision on an attempt past its key window never calls the provider** (ADR-026 (c)). The person has looked; Tally records what they saw.
6. **No personal data in the decision row** beyond the staff user's subject (F15's spirit). The "why" is free text, and the runbook says not to put card or household data in it.

## Target shape

| Module | Change |
|---|---|
| `payment` | A person's decision on an UNKNOWN attempt: SUCCEEDED with the charge ID, or decision 1's choice. A decision on a settlement mismatch. A decision table with its named guard. Endpoints under `/v1/admin/payments/…` |
| `invoicing` | A command to record a refund made for a REFUND_DUE upgrade intent, with who, when and the refund ID (decision 2). Endpoint under `/v1/admin/upgrades/…` |
| `platform` | Nothing new: `Caller` and `IdempotentEndpoints` as they are |
| docs | design.md §5 (the new transition, if decision 1 is A), §8 (the admin endpoints); the three runbooks; README rows for decisions 1 to 3 |

No module gets a new dependency: Payment's decision publishes `PaymentSucceeded` as `Corrections` does today, and Invoicing reacts as it already does.

## In scope

- Everything in "Target shape".
- `openapi.yaml`: the admin decision endpoints, with their 401, 403, 404 and 409 answers.
- Metrics: decisions recorded, by kind (`tally.payment.decisions{kind}`). The existing alerts (`PaymentUnknownPastKeyWindow`, `SettlementMismatch`, `UpgradeRefundDue`) clear once their decision is recorded.
- The three runbooks: the command replaces the SQL, and the "Never" sections stay.

## Out of scope

- Refunds made by Tally (decision 2, option B), disputes and chargebacks.
- A second staff role, or four-eyes approval (topic tracker I-06). One scope, as ADR-053 decided.
- A screen. The API is enough; a screen like ADR-055's can follow.
- Finance's booking of a loss (decision 3). Tally records it; booking is outside Tally.

## Spikes, before PR-2

Write the findings in `docs/briefs/slice-6-spikes.md`, each with a test that pins it.

| Spike | Question |
|---|---|
| S-1 | The race in rule 4: reconciliation resolves an UNKNOWN attempt while a person's decision commits. With today's locking, does exactly one win, and does the loser fail cleanly? Show it with a test that forces both orders |
| S-2 | What `Corrections` and the collection request do when the person decides SUCCEEDED for an attempt that is not the latest of its reference (ADR-026's "an earlier attempt learns nothing from the lookup"). Is the decision allowed, and what does Invoicing see? |
| S-3 | Kill Bill: how an administrator fixes a payment's state (its "fix payment state" endpoint), and what it records. Path:line citations; mark anything not read in the code as "inference" |

## Pull requests, in order

Write each acceptance test before its implementation, and show it red first.

### PR-0 · Spikes
S-1 to S-3, tests only, and the spikes document.

### PR-1 · Docs: adopt this brief (no code)
- README: rows for decisions 1 and 2, and row 022 becomes decided (option C).
- design.md §5 and §8.
- CLAUDE.md: the current slice is `docs/briefs/slice-6.md`.

### PR-2 · A person's decision on an unknown attempt
The decision table and its guard; the transition(s); the endpoint. AT-31 and AT-32.

### PR-3 · A person's decision on a settlement mismatch
The mismatch decision; decision 3's behaviour. AT-33.

### PR-4 · Recording a refund made for an upgrade
Decision 2, option A. AT-34.

### PR-5 · Runbooks, metrics and alerts
The three runbooks name the commands. The decision metric, and promtool tests showing each alert clears after its decision. F14 must pass.

### PR-6 · Report
`docs/briefs/slice-6-report.md` with the six points of CLAUDE.md. The audit covers 013, 018, 021, 022, 026, 027, 053, 062 and the new rows.

## Acceptance tests

| AT | Name | Passes when |
|---|---|---|
| AT-1 to AT-30 | kept | They pass |
| AT-31 | A person records a charge on an unknown attempt | An attempt is UNKNOWN past its key window. A staff token records SUCCEEDED with the provider's charge ID: the attempt is SUCCEEDED, `PaymentSucceeded` is published once, the invoice is PAID, and the decision row holds who, when and why. The same request again, with the same key, gives the same answer and changes nothing. The provider is not called |
| AT-32 | A person records "not charged" | Decision 1, option A: the attempt is TECHNICAL_FAILURE, no event, and a new attempt with a new key follows; Collections opens no case |
| AT-33 | A person decides a settlement mismatch | Each of the four kinds can be decided and closes with its decision row. A `RECORDED_NOT_SETTLED` decision follows decision 3, option C: the decision is recorded, and nothing changes in Invoicing or Access |
| AT-34 | A refund made is recorded | A REFUND_DUE upgrade intent: a staff token records the refund with the provider's refund ID; `UpgradeRefundDue`'s gauge drops to 0; a second record of the same refund is refused, under its named guard |
| AT-35 | Only staff decide, and every decision is guarded | For each decision endpoint: no token, 401; a household's token, 403; an unknown attempt, mismatch or intent, 404; no `Idempotency-Key`, 400; a decision racing reconciliation, one wins and the loser gets 409 with nothing changed |

## Stop and ask, instead of deciding, when

- A decision needs a transition the user did not choose: anything beyond UNKNOWN → TECHNICAL_FAILURE by a person's decision, and the existing UNKNOWN → SUCCEEDED.
- A module needs a dependency that the pinned graph does not have.
- Any change to `contracts/access-facts/v1/`.
- S-1 shows that the race in rule 4 cannot be decided by the existing locks.
- The provider's behaviour must change in the fake (rule 12).

## Evidence used for this brief

- `main` at 1f2efe6:
  - `payment/domain/PaymentAttempt.java` (the transition table), `payment/application/Corrections.java`, `payment/domain/MismatchKind.java`, `payment/domain/PaymentGateway.java`, `payment/FailureReason.java`;
  - V31 (`settlement_mismatch`), V53_2 (`refund_recorded_at`);
  - `platform/internal/ApiSecurity.java` (`/v1/admin/**`).
- Runbooks: `unknown-payment-past-key-window.md`, `settlement-mismatch.md`, `upgrade-refund-due.md`.
- `docs/architecture/v2/README.md` rows 013, 018, 021, 022, 026, 053 and 062; the topic tracker, rows D-27 and I-06; `fake-provider/CONTRACT.md` §7.
- Linear: WAR-50, WAR-68.
- Not verified here: how Kill Bill fixes a payment's state (S-3), and whether today's locks decide the race (S-1).
- The build was not run for this brief. It adds one document.
