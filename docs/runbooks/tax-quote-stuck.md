# Runbook: tax quote stuck

An invoice whose tax cannot be quoted waits in `DRAFT` on the `tax-quote` money queue and is retried every few seconds (`tally.tax.retry-delay`, ADR-050). Nothing is invoiced, charged or sent to Payment for it until tax answers. Because every retry moves the item's due time forward, `BillingBehind` and `BillingStalled` do not see it. `TaxQuoteStuck` does (ADR-052).

## Who

The billing team's on-call engineer (Design Record §11).

## When

**`TaxQuoteStuck`** (page, D6): the oldest `tax-quote` item that has been tried at least once is over 1 hour old and not finished. D6 allows four hours to issue an invoice.

## See what is wrong

```sql
-- Draft invoices waiting for tax, oldest first.
SELECT q.queue_key AS invoice_id, q.status, q.attempts, q.created_at, q.due_at, q.last_error
FROM invoicing.tax_quote_queue q
WHERE q.status IN ('READY', 'IN_PROCESSING', 'FAILED')
ORDER BY q.created_at;

-- The invoices themselves: unissued, with no issue date.
SELECT id, account_id, status, amount_minor, currency, billed_for
FROM invoicing.invoice
WHERE status = 'DRAFT' AND issued_at IS NULL
ORDER BY billed_for;
```

In Prometheus:
- `tally_queue_oldest_retrying_age_seconds{queue="tax-quote"}`: the alert's age;
- `tally_queue_waiting{queue="tax-quote"}`: items due now;
- `tally_queue_failed{queue="tax-quote"}`: items that failed for another reason (`MoneyQueueItemsFailed` pages for these).

Log lines: `Tax for invoice <id> is unavailable` (first attempt) and the worker's retry lines.

## What to do, by cause

### (a) The tax service has an outage
Nothing to do in Tally. Invoices are issued, with tax, when it answers: each draft goes to tax quoted, then to payment pending (or paid), and is invoiced once (ADR-050). Record the outage window in the incident ticket and tell finance how many invoices waited (the first query).

### (b) Only Tally cannot reach it
Check `tally.tax.base-url`, the timeouts (`connect-timeout`, `read-timeout`) and whether `tally.tax.unavailable` was left set. If it was, unset it and restart; no call is made while it is on. Fix the address, credentials or network, and the queue drains on its own.

### (c) One country has no rate
An unknown jurisdiction counts as unavailable. Check the account's country against the entries under `tally.tax.rates` (or the service's list), and add the missing rate. Do not change the account's country to get past this.

### (d) The account has no country
During release 1's rollout the previous release could open accounts without a country (ADR-058). Release 2 does not quote tax for them: their invoices wait as drafts, and an upgrade is refused (ADR-064). The log line is `Account <id> has no country; invoice <id> ...`.

```sql
-- Accounts without a country, with their waiting drafts.
SELECT a.id AS account_id, a.created_at, count(i.id) AS waiting_drafts
FROM account.account a
LEFT JOIN invoicing.invoice i ON i.account_id = a.id AND i.status = 'DRAFT' AND i.issued_at IS NULL
WHERE a.country IS NULL
GROUP BY a.id, a.created_at
ORDER BY a.created_at;
```

Find each account's real country from a source that states it: the household itself, through support. Do not guess it, and do not use a default: tax and flags follow the country (ADR-065). Record it as an ISO 3166-1 alpha-2 code, one account at a time:

```sql
UPDATE account.account SET country = '<CC>' WHERE id = '<account id>' AND country IS NULL;
```

The next retry quotes tax and issues the waiting drafts; nothing else is needed. Release 3 does not deploy while any account has no country (ADR-065, `release-3-accounts-without-country.md`).

## Never

- **Never issue a draft by editing its row** (status or `issued_at`): an issued invoice is never edited (I1), and one issued without tax under-bills the household and creates a VAT liability (ADR-050).
- Never set a zero rate to clear the queue.
- Never delete queue rows: the draft would never be issued and nothing would show it.
