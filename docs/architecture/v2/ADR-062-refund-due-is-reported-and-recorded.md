# ADR-062. A refund that is due is counted, alerts, and is recorded once made

**Status:** Accepted (confirmed by Waleed Arafa, 2026-11-29), 29 November 2026 (review 2 of #95, gap "nothing reports a refund that is due").

## Context

ADR-057 and ADR-061 close an upgrade intent `REFUND_DUE` when the household was charged and got nothing for it. That was only a `log.error`. Tally has no refund command: a refund is made in the provider's dashboard (`invariant-violated.md`). So money owed to a household could stay owed, and nothing showed it.

## Decision

- **Recorded.** `invoicing.upgrade_intent` gains `refund_recorded_at TIMESTAMPTZ NULL` (V53_2, additive, ADR-009). A refund due is an intent with `closed_reason = 'REFUND_DUE'` and `refund_recorded_at IS NULL`. Once the refund is made in the provider's dashboard, an operator records it by setting `refund_recorded_at`, as the runbook `upgrade-refund-due.md` says. Tally still makes no refund itself.
- **Counted.** A Micrometer gauge `tally.invoicing.upgrade.refunds_due` (Prometheus `tally_invoicing_upgrade_refunds_due`), read from the database when scraped, as `tally.payment.settlement.mismatches` is: the number of refunds due not yet recorded.
- **Alerted.** `UpgradeRefundDue` (ticket, D2): `max(tally_invoicing_upgrade_refunds_due) > 0`, `max` because every instance reads the same value. A ticket, not a page: the household is owed money, but nothing gets worse by the minute. Unit-tested firing and quiet (F14).
- **Runbook.** `docs/runbooks/upgrade-refund-due.md`: find the intents, check the provider's charge, refund it in the dashboard, record it, tell the household.

## Consequences

- A refund due stays visible until a person records it.
- Recording is a manual `UPDATE` on Invoicing's own table, done by an operator after the refund. A refund flow in Tally (Payment asking the provider) is a separate decision.
- The previous release ignores the new column during a rolling deploy.

## Rejected

- A new closure value `REFUNDED`: the previous release reads `closed_reason` into an enum and would fail on a value it does not know, and V61's check constraint would have to be replaced.
- A page: nothing is lost by waiting for working hours.
