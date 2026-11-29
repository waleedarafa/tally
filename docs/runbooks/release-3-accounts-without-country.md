# Runbook: release 3 refuses accounts without a country

Release 3's migration `V63_1` stops the deploy while any account has no country (ADR-065). Release 3 never guesses a country: tax and flags follow it.

## Who

The engineer deploying release 3 (the contract PR, branch `inkling/contract-release-2`), with support for the households.

## When

- **Before deploying release 3**, always: run the first query below. It must return no row.
- **Release 3 does not start** and its log shows Flyway failing on `V63_1` with `accounts have no country (ADR-065)`. Release 2 is still running and serving; nothing was changed.

## See what is wrong

```sql
-- Accounts without a country, oldest first, with their invoices still waiting for tax.
SELECT a.id AS account_id, a.created_at, a.currency, a.time_zone, count(i.id) AS waiting_drafts
FROM account.account a
LEFT JOIN invoicing.invoice i ON i.account_id = a.id AND i.status = 'DRAFT' AND i.issued_at IS NULL
WHERE a.country IS NULL
GROUP BY a.id, a.created_at, a.currency, a.time_zone
ORDER BY a.created_at;
```

These accounts were opened by the previous release while release 1 rolled out (ADR-058). Release 2 keeps their invoices as drafts and `TaxQuoteStuck` pages for them (ADR-064, `tax-quote-stuck.md`, cause (d)).

## What to do

1. For each account, get the real country from a source that states it: the household, through support. The currency and the time zone are not evidence.
2. Record it as an ISO 3166-1 alpha-2 code, one account at a time:

   ```sql
   UPDATE account.account SET country = '<CC>' WHERE id = '<account id>' AND country IS NULL;
   ```

3. Wait for release 2 to issue the waiting drafts (the next tax-quote retry does it), then run the first query again. When it returns no row, deploy release 3 again.

## Never

- Never set a default country (`US` or any other) to get the deploy through: the household's tax and flags would be wrong and nothing would show it.
- Never edit or delete `V63_1`, or mark it applied by hand in `flyway_schema_history`.
- Never edit a waiting draft's row to issue it (see `tax-quote-stuck.md`).
