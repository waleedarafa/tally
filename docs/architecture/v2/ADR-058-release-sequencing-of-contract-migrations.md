# ADR-058. Release sequencing of the contract migrations in #95 and #96

**Status:** Accepted (Waleed Arafa, 2026-11-28, option A). Proposed the same day from the review of #95 finding 7 and #96 finding 5.

## Context

ADR-009 requires expand and contract over two releases, so a rolling deploy works while the previous release still runs. The review found three steps in the stack that break it:

- **V55** (#95) makes `account.country` NOT NULL in the same release that V54 adds it. The previous release (`main`) does not write `country`, so its `POST /v1/accounts` fails with 500 during the deploy.
- **V52** (#95) drops `subscription_one_live_subscription_per_account`, which the previous release's sign-up guard still relies on.
- **V57** (#96) lets invoices be stored as DRAFT. The previous release maps `Invoice.status` with `@Enumerated(STRING)` and has no DRAFT, so loading a DRAFT row throws (`invoicesFor`, `CaseSettlement.settleWithInvoicing`, `forPaymentReference`).

The standing rule is that an applied Flyway migration is never edited. These migrations have only been applied to throwaway test databases (Testcontainers) and local runs; nothing outside this Mac has them. Fixing this properly needs a release boundary inside the stack, which is a decision, not a code fix.

## Options

A. **Move the contract steps to a later release.** Remove V52 and V55 from #95 and add them back, renumbered, in a follow-up PR merged after #95 is deployed. For V57, ship the DRAFT enum value (and a status converter that maps an unknown value to UNKNOWN) one release before anything writes DRAFT, so #96 becomes two releases. This removes migration files that have been applied in test databases, so it needs an exception to "never edit an applied migration".

B. **Compensate in this release.** Add a new migration that drops NOT NULL on `account.country` again (the new code treats a missing country as not known) and re-tighten it next release. V52 and V57 cannot be compensated this way: re-creating the one-live index breaks ADR-046, and the previous release cannot read DRAFT whatever this release does.

C. **Accept a stop-the-world deploy for this release** and record it as an exception to ADR-009: stop every instance of the previous release, migrate, start the new release.

## Recommendation

A for V52 and V55 (nothing has been deployed, so renumbering is safe), and A for V57. If a rolling deploy is not needed for this learning project's next release, C is the least work.

## Decision

Option A, chosen by Waleed Arafa on 28 November 2026. Waleed's choice is the exception to "never edit an applied migration", and it covers only V52, V55 and V57. Those three had only been applied to Testcontainers and local databases. A local database that already ran them must be recreated, because Flyway will report the removed or changed versions.

The stack ships in three releases, each safe to roll out while the one before it is still running:

1. **Release 1: #98 then #95 (expand only).**
   - V52 is removed. The index `subscription_one_live_subscription_per_account` stays. While it exists, sign-up maps it to 409 `/problems/already-subscribed`, as `main` does. A retry with the same Idempotency-Key still returns the existing row (ADR-045). The rest of ADR-046 ships unchanged: account-row locking and per-subscription invoice overlap. Several live subscriptions per account start only in release 3.
   - V55 becomes `V55__account_country_format.sql`. It keeps only the `account_country` CHECK, which a NULL passes. `account.country` stays nullable in the database, but `POST /v1/accounts` still requires it. An account that the previous release opens during the deploy has no country. It reads as "country not known": flags skip their country assignments for it, and `AccountResponse.country` may be null.
   - `InvoiceStatus` gains DRAFT and TAX_QUOTED. `InvoiceStatusConverter` reads any status this release does not know as UNKNOWN, and UNKNOWN is never written. Release 1 never writes DRAFT or TAX_QUOTED. It only reads them, as invoices that are not payable and not settled.
2. **Release 2: #96 then #97.** V57 ships unchanged: it widens the status check and makes `issued_at` nullable. From this release on, invoices are written as DRAFT or TAX_QUOTED. Release 1 can already read them.
3. **Release 3: the contract PR, branch `inkling/contract-release-2`.** It is merged and deployed only after release 2 is fully rolled out.
   - V63 drops `subscription_one_live_subscription_per_account`, which was V52. ADR-046's several live subscriptions start here, and sign-up stops producing already-subscribed.
   - V64 backfills a NULL `account.country` to `US`, as V54 did, and then sets it NOT NULL. The previous release, release 2, always writes a country.

These tests prove the previous release's behaviour is safe:
- `AccountWithoutCountryIT`: an account inserted without a country is accepted and can be read.
- `DraftInvoiceReadIT` and `InvoiceStatusConverterTest`: DRAFT reads as DRAFT, and an unknown status reads as UNKNOWN.
- Sign-up tests: a second live subscription is refused while the guard exists.
