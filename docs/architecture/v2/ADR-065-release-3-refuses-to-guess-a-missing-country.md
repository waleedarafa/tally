# ADR-065. Release 3 refuses to guess a missing account country

**Status:** Accepted (confirmed by Waleed Arafa, 2026-11-29), 29 November 2026 (review 2 of #99, nit on V64).

## Context

ADR-058 (option A) says release 3's V64 "backfills a NULL `account.country` to `US`, as V54 did, and then sets it NOT NULL". The only accounts V64 can find without a country are those the previous release opened while release 1 rolled out. Nothing says they are American. From release 3 on, their tax (ADR-050) and their flags would follow US, and no one would be told.

Release 2 already treats such an account as "tax not known" and pages through `TaxQuoteStuck` (ADR-064). So by the time release 3 deploys, an operator has had the chance to record each account's real country.

V64 is not edited. ADR-058's exception to "never edit an applied migration" named only V52, V55 and V57, and a guard placed before V64 gets the same result without touching it.

## Decision

1. **A guard before V64.** A new migration, `V63_1__account_country_must_be_known.sql`, fails if any `account.account` row has no country. Its error names the count and points to the runbook. V64 runs only after it, so V64's `UPDATE ... SET country = 'US' WHERE country IS NULL` matches no row and no account is ever set to US by a guess. V64's own comment about the backfill is superseded by this record.
2. **The deploy stops, the old release keeps running.** Flyway runs V63_1 in a transaction; when it fails, nothing of release 3's schema is applied and release 3's instances do not start. Release 2 keeps serving. This is the safe direction of a rolling deploy (ADR-009).
3. **An operator records the real country first.** Runbook `release-3-accounts-without-country.md` lists the accounts and says to take each country from a source that states it (the household, through support), never a default. Release 2 then issues the waiting drafts by itself (ADR-064), and the deploy is retried.

## Consequences

- No account's tax or flags change country without a person deciding it.
- Release 3 cannot deploy while an account has no country. That is intended: the alternative is a wrong tax silently.
- `AccountCountryGuardIT` proves both sides: with a country missing, migrating fails and the row is untouched; with every country set, V64 applies and keeps the recorded country.
- V54 (release 1) set US for the accounts that existed before `country` did. It is applied and is not changed here.

## Rejected

- **Keep V64's US backfill and list the accounts in a runbook** (the review's suggestion): the accounts would already be taxed as US before anyone read the list.
- **Edit V64** to drop the backfill: it would stretch an exception Waleed granted for three named migrations, and the guard gets the same result without it.
- **Backfill from the time zone or the currency:** neither states where the household lives; it is still a guess.
