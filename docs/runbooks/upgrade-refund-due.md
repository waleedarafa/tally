# Runbook: upgrade refund due

An upgrade's charge succeeded, but the household got nothing for it (ADR-057, ADR-061, ADR-062):
- the plan could not change when the charge succeeded (for example the subscription had ended), or
- the provider first reported a decline and then the charge, after the household had already paid again for the same change, or after the period ended.

Tally makes no refund itself. A person refunds the charge in the provider's dashboard and records it.

## Who

The billing team, in working hours (a ticket). The refund itself goes to whoever may refund in the provider's dashboard (finance).

## When

**`UpgradeRefundDue`** (ticket, D2): `max(tally_invoicing_upgrade_refunds_due) > 0`. The gauge counts upgrade intents closed `REFUND_DUE` whose refund is not recorded.

## See what is wrong

```sql
SELECT payment_reference, account_id, subscription_id, new_plan_id, period_invoice_id, closed_at, quote::text
FROM invoicing.upgrade_intent
WHERE closed_reason = 'REFUND_DUE' AND refund_recorded_at IS NULL
ORDER BY closed_at;
```

The log line for each one names the reason: `was charged but subscription ... did not move to plan` (the plan could not change) or `was reported declined and then charged` (a late success, ADR-061).

For each `payment_reference`:

```sql
SELECT id, number, state, charge_id, amount_minor, currency, created_at, updated_at
FROM payment.payment_attempt
WHERE reference = '<payment_reference>'
ORDER BY number;
```

Expect one SUCCEEDED attempt with the provider's `charge_id`.

For a late success, also check what the household did get:

```sql
SELECT payment_reference, closed_reason, completed_at
FROM invoicing.upgrade_intent
WHERE period_invoice_id = '<period_invoice_id>'
ORDER BY payment_reference;
```

Another intent of the same period invoice that completed is the charge that bought the change; the one flagged here is the duplicate.

## What to do

1. In the provider's dashboard, find the charge by `charge_id`. Check it was made, for the amount Tally shows, and not already refunded.
2. Refund that charge in the provider's dashboard, in full. Note the provider's refund ID.
3. Record the refund in Tally, one intent at a time:
   ```sql
   UPDATE invoicing.upgrade_intent
   SET refund_recorded_at = now()
   WHERE payment_reference = '<payment_reference>'
     AND closed_reason = 'REFUND_DUE' AND refund_recorded_at IS NULL;
   ```
   Expect `UPDATE 1`. The alert clears at the next scrape once no refund due is left.
4. Write the provider's refund ID, the reference and the date in the ticket.
5. Tell the household: the charge was refunded, and why (the plan could not change, or they were charged twice). If they still want the upgrade, they can ask again.

## Never

- Never record a refund before the provider shows it made.
- Never change `closed_reason`, `completed_at` or `closed_at` by hand.
- Never refund a charge whose intent completed: that household has its plan.
