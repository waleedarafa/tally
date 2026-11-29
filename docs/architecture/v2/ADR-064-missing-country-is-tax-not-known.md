# ADR-064. Release 2 treats a missing account country as tax not known

**Status:** Accepted (confirmed by Waleed Arafa, 2026-11-29), 29 November 2026 (review of #99, finding on release 2; pointer on #96).

## Context

ADR-058 lets the previous release open accounts without a country while release 1 rolls out; release 1 reads them as "country not known". Release 2's tax code did not: `TaxRequest` requires a country, and `InvoiceIssuer.issue` built it before the `try` that stores a DRAFT. So in release 2 every invoice of such an account threw a `NullPointerException` in the listener: no DRAFT, nothing queued, and each resubmission of the publication failed the same way, until release 3. `TaxQuoteWorker` and the upgrade's tax quote built the same request.

## Decision

An account without a country is a case of "tax not known" (ADR-050), not an error:

- **Invoices.** `InvoiceIssuer` does not call `TaxRates` when the account has no country. It stores the invoice as DRAFT and queues it on the tax-quote queue, as for `TaxUnavailableException`. The sign-up's first invoice and every renewal are kept.
- **Retries.** `TaxQuoteWorker` does not call `TaxRates` for a DRAFT whose account has no country: the item comes back after the retry delay, like an unavailable tax service. Once the account has a country, the next attempt quotes the tax and issues the invoice.
- **Upgrades.** An upgrade of an account without a country is refused before an intent is placed or anything is charged, with `TaxUnavailableException`, the same answer as a tax service that cannot answer.
- **Seen.** A DRAFT that waits is what `TaxQuoteStuck` (#97) pages on, and its runbook says how to find an account without a country. Release 3 does not guess the country (ADR-065).

## Consequences

- No invoice of such an account is lost or fails in a listener; it waits as a DRAFT until a real country is recorded.
- The household is not charged for those periods until then. That is the same as a tax outage, and it pages.
- `TaxRequest` still requires a country: nothing quotes tax without one.

## Rejected

- Backfilling a country in release 2: there is no source for it (ADR-065).
- Quoting with a default country: the tax would be wrong without anyone knowing.
