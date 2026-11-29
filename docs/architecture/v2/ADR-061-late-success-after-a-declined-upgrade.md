# ADR-061. A success that arrives after an upgrade's decline completes the upgrade, or is due for a refund

**Status:** Accepted (confirmed by Waleed Arafa, 2026-11-29), 29 November 2026 (review 2 of #95, D2).

## Context

ADR-057 closes an upgrade intent `DECLINED` on a resolved decline, and the next attempt charges `INV-<adjustment id>-retry-<n>`. Payment can later correct a decline to a success: `Corrections.charged` records DECLINED → SUCCEEDED (the case `ProviderFalseDecline` alerts on) and publishes `PaymentSucceeded`. `UpgradeService.completeAfterCharge` returned early for any closed intent, so:

1. the household had paid, with no plan change, no documents and no `REFUND_DUE`;
2. if the household had retried and the retry also succeeded, it had paid twice, and nothing said so.

ADR-057 is not edited.

## Decision

A `PaymentSucceeded` for an intent closed `DECLINED` is a late success. Invoicing handles it in the same transaction as any completion:

- **Refund due** when another charge already covers the same change, or the change no longer applies:
  - the adjustment of the same sequence already exists (an attempt of the same adjustment completed), or
  - the intent's period invoice is not the subscription's current period invoice (the period it priced has ended), or
  - another intent of the same period invoice is open (a retry's charge is in flight).

  The intent moves from `DECLINED` to `REFUND_DUE` (only from `DECLINED`; a completed or `REFUND_DUE` intent is never changed). No document is issued and the plan does not change. It is reported as every other refund due (ADR-062).
- **Completes the upgrade** otherwise. The intent is reopened (`DECLINED` → open) by one `UPDATE`, which the named index `upgrade_intent_one_open_per_period_invoice` guards: if a retry placed an open intent at the same time, the reopen fails on that index and the late success is refund due. A reopened intent completes as ADR-057 says: plan change first; if that returns false, `REFUND_DUE`; else the paid adjustment, the credit note, and `completed_at`.
- A duplicate `PaymentSucceeded` for the same reference changes nothing twice: after a failed reopen the intent is read again, and only one still `DECLINED` is moved to `REFUND_DUE`.
- A retry that loses the race to a reopened intent charges the stored intent's reference, which Payment already holds as succeeded, so nothing more is charged (ADR-057).

## Consequences

- A corrected false decline is never lost: the household gets its plan, or the charge is flagged for a refund.
- A household that retried after a false decline and paid twice has exactly one charge flagged `REFUND_DUE`, the later-reported one.
- When the late success cannot complete because a retry is still in flight, the late charge is flagged even if the retry is later declined. The household then has its money back and can ask again; it never pays twice for one change.
- The rule keys on the intent's own state and the business tables (adjustment invoice, period invoice, the named index), not on queue rows (CLAUDE.md rules 7 and 11).

## Rejected

- Completing the late success and refunding the retry instead: the retry may still be in flight, and its outcome is not known when the late success arrives.
- Ignoring the late success and relying on the provider-false-decline runbook: that runbook checks the provider shows one charge, but nothing in Tally would show the household got nothing for it.
