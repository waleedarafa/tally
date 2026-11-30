# Slice 5 report: Plan changes, billing flags and tax

Slice 5 has no brief. Its scope came from Linear: WAR-62, WAR-64, WAR-65, WAR-66, WAR-67, WAR-85 and WAR-91, and the follow-ups of WAR-66 and WAR-67. It built:
- the subscription's states, and plan changes with proration;
- the billing day on the account, and several live subscriptions per account;
- dated offer versions;
- the account country and billing flags, with an admin API and screen;
- tax on invoices, with a wait-and-retry path when tax is down;
- the telecom partner translator in Access.

The code was written by a local model (Inkling) on branches `inkling/*`. Each pull request was reviewed in this repository by Claude Code: findings were posted as comments, fixed, and reviewed again. Records cite numbers as CLAUDE.md asks: `ADR-NNN` for the second design, `FR-NNN` for the first run, `Dn` for drivers.

**Pull requests, merged in the order ADR-058 sets:**

| Release | PR | What | Merge commit | Tag |
|---|---|---|---|---|
| 1 | #98 | Plan changes, subscription states, the account's billing day, dated offer versions (WAR-62, WAR-64, WAR-65, WAR-85, WAR-91); split out of #95 | ab039b8 | |
| 1 | #95 | WAR-66: account country and billing flags | 9f30417 | `release-1` |
| 2 | #96 | WAR-67: tax rates and tax invoices | 907eb76 | |
| 2 | #97 | WAR-67 follow-ups: upgrade tax, the stuck-tax alert, the flags admin API and screen, adjustment invoice IDs, the telecom partner translator | cca9471 | `release-2` |
| 3 | #99 | Release 3: the contract migrations V63, V63_1 and V64 (ADR-058, ADR-065) | 1321a79 | `release-3` |

**Builds.**
- Every pull request's head passed CI before it was merged: billing's commit and acceptance stages, and Access's pipeline.
- One Access commit stage on #97 failed once (`AccessRecoveryIT.aReadingThreadThatEndsBreaksLiveness`). It passed on its one re-run, and no Access code had changed since the last green run (§3.3).
- The five merges were made one after another, with no deploy between them (§3.1, 1).
- `./mvnw verify` on JDK 25, on `main` at 1321a79 plus this report: BUILD SUCCESS.
  - The fake provider ran 20 tests.
  - Access ran 34 unit and 41 integration tests.
  - Billing ran 374 unit and 352 integration tests.
  - At the end of Slice 4, Access had 18 and 26, and billing 178 and 283.

**Where the decisions are recorded.**
- The user's decisions given in chat are posted verbatim on the pull request they concern: ADR-058 on #95 and #96; the confirmations of ADR-054 to 057 and ADR-059 to 065 on #95 to #99.
- The reviews are comments on the same pull requests: two rounds on #95, #96 and #97, and one on #99.

## 1. What was built, and the tests that show it

The slice had no brief, so it had no numbered acceptance tests. The table lists, for each piece of work, the tests that act as its acceptance tests. Every test named here exists on `main` and passes in CI, except where a row says otherwise.

| Work | What it does | Tests | Result |
|---|---|---|---|
| Subscription states (WAR-62) | TRIAL, ACTIVE, CANCELLING, ENDED. A trial's renewal waits until the trial ends; a cancelling subscription ends when its renewal comes due | `SubscriptionTransitionsTest`, `SubscriptionLifecycleTest`, `NonActiveRenewalIT` | pass |
| Plan changes (WAR-62; ADR-040 to 042, 044) | An upgrade is charged first (ADR-041). Then a credit note and a paid adjustment invoice are issued, and the plan moves. The period invoice never changes (ADR-040). It is refused while the period invoice is unpaid (ADR-042). A second upgrade in one period credits the adjustment being left (ADR-044) | `UpgradeIT`, `UpgradeCommandTest`, `UpgradeCompletionTest`, `InvoiceAdjustmentIT`, `CreditNoteTest`, `CreditNotePersistenceIT`, `ProrationQuoteTest`, `PeriodInvoicePaidGuardTest`, `SubscriptionChangePlanTest` | pass |
| A failed or racing upgrade (ADR-057, 060, 061, 062) | A declined upgrade closes its intent, and a retry charges a fresh reference. Two upgrades at the same time leave one open intent, and the loser charges the stored one. A late success completes the upgrade, or is a refund due. A refund due is counted and alerts | `UpgradeIT`, `UpgradeCommandTest`, `UpgradeCompletionTest`, `RefundsDueMetricsIT`; promtool tests of `UpgradeRefundDue` | pass |
| The billing day on the account (WAR-91, WAR-64; ADR-043) | Set once, by the first sign-up. A later subscription has a short first period, priced by days. Only a first period is prorated | `FirstPeriodTest`, `PeriodPriceTest`, `AccountTest` | pass |
| Several live subscriptions (WAR-64; ADR-045, 046) | A sign-up is identified by account and `Idempotency-Key`. The one-live guard is dropped in release 3 (V63) | `SubscriptionApiIT`, `SignUpApiIT`, `SignUpOtherConstraintIT` | pass |
| Dated offer versions (WAR-65; ADR-047) | A version takes effect on a date. A sign-up uses the version in force on the account's date | `OfferTest`, `CurrentVersionTest`, `OfferVersionEffectiveDateIT`, `OfferVersionEffectiveFromIT`, `OffersApiIT` | pass |
| Account country (WAR-66) | Required on `POST /v1/accounts`, as an ISO code. Nullable in releases 1 and 2, then NOT NULL in release 3 (ADR-058, 065) | `AccountTest`, `AccountCountryRequiredIT`, `AccountCountryGuardIT`, `ContractIT` | pass |
| Billing flags (WAR-66; ADR-048, 049) | A catalogue in its own module, kept as a snapshot. An account assignment wins, then a country one, then the default. Every defined flag's state is recorded in `QuoteReason` | `FlagTest`, `FlagPersistenceIT`, `QuoteFlagsTest`, `QuoteFlagsIT` | pass |
| Flags admin (ADR-053, 055) | Ten admin operations under `/v1/admin/flags`, with scope `billing:admin`, idempotent. A screen at `/admin/flags/` | `FlagsAdminServiceTest`, `FlagsAdminApiIT`, `FlagsAdminScreenIT`, `ContractIT` | pass |
| Tax (WAR-67; ADR-050, 064) | Per-line VAT, half up. When tax is down, or the country is not known, an invoice waits as DRAFT and is retried. A permanent refusal fails the money-queue item, which pages. A zero-total draft publishes InvoiceIssued and InvoicePaid at versions 1 and 2 | `InvoiceTest`, `AclTaxRatesTest`, `TaxPropertiesTest`, `TaxQuoteFlowTest`, `TaxInvoiceIT` (AE 5%, US exempt), `TaxOutageIT`, `ZeroTotalDraftIT`, `DraftInvoiceReadIT`, `InvoiceStatusConverterTest` | pass. **`AccountWithoutCountryInvoiceIT`, which ADR-064 names, was deleted by #99** (§6) |
| Upgrade tax (ADR-051, 060) | Tax is quoted when the upgrade is asked for. The credit, VAT included, is capped before the charge. An upgrade that would collect nothing after VAT is refused | `UpgradeIntentTaxTest`, `UpgradeTaxIT`, `UpgradeIntentTaxPersistenceIT`, `InvoiceAdjustmentTaxTest` | pass |
| Stuck tax (ADR-052) | `TaxQuoteStuck` pages when a tax-quote item has retried for over an hour | `TaxQuoteStuckIT`, `HealthMetricsIT`; promtool tests | pass |
| Adjustment invoice IDs (ADR-054) | A name-based UUID of the period invoice and a sequence, pinned with golden values | `DocumentIdentityTest`, `UpgradeIT` | pass |
| Telecom partner translator (A-11; ADR-056, 059) | Partners post notice v1 to Access with a partner token, scope `access:partner`. A bundle is applied only for a higher partner sequence, and an ACTIVE bundle gives access | `PartnerNoticeTranslatorTest`, `PartnerBundleIT`, `PartnerNoticeEndpointIT`, `AccessRulesBundleTest`, `AccessContractIT` | pass |
| AT-1 to AT-30 | Kept. Eight acceptance tests changed only to send a country, or for the second live subscription | `AT01`, `AT12`, `AT18`, `AT20`, `AT22`, `AT26`, `AT28`, `AT29` | pass |

## 2. Spike findings

The slice ran no spikes. Two checks against libraries came up in the reviews:
- **Spring Boot's welcome page** is served only at `/`. So `/admin/flags/` answered 404 until a view controller forwarded it (#97 review, fixed in 628ba9f).
- **Hibernate's `@Enumerated(STRING)`** throws on an unknown value. It does not apply `@JsonEnumDefaultValue`. So the previous release could not read DRAFT until `InvoiceStatusConverter` read an unknown status as UNKNOWN (#96 review; ADR-058).

## 3. Deviations from the decision records and the standing rules, and why

### 3.1 Deviations

| # | What | Why | Where |
|---|---|---|---|
| 1 | **ADR-058's three releases were merged one after another, with no deploy between them.** Release 1's and release 2's rolling-deploy guarantees have never been run against a previous release | Nothing is deployed. The tags `release-1`, `release-2` and `release-3` mark each release's last commit, so one can be deployed and tested against the next later | 29 November |
| 2 | **An applied migration was edited again:** V61 was renamed V53_1, so that each release's migrations sit above the previous release's (ADR-063) | Flyway refuses an out-of-order version. This goes beyond ADR-058's exception, which named only V52, V55 and V57. The user confirmed ADR-063 on 29 November | #98 (310dc58) |
| 3 | **The module graph was widened:** a new module `flags` (`shared, platform`), and `offers → flags` (ADR-048) | Flags are evaluated by Offers and Pricing. CLAUDE.md rule 1 and FR-040 ask for approval first. ADR-048 was "taken by delegation" when it was built; the user confirmed it on 30 November 2026 (§4.3, 1) | #95 |
| 4 | **Partner notices take no `Idempotency-Key`**, an exception to CLAUDE.md rule 13 (ADR-059) | The partner's sequence makes a repeat harmless. The user confirmed ADR-059 on 29 November | #97 |
| 5 | The first back-office endpoint chose staff authorisation: one scope, `billing:admin` (ADR-053) | ADR-032 left staff roles "to the first back-office endpoint". The user confirmed ADR-053 on 30 November 2026 (§4.3, 1) | #97 |
| 6 | The tax service's answer is not stored, so an invoice records only the rate it applied | ADR-050 rejects issuing with a cached or last-known rate | #96 |

### 3.2 Where the code disagrees with the design, and what was done

- **design.md §3 (the dependency graph) and CLAUDE.md rule 1 (the list of modules) did not name `flags`**, though the pinned graph (`module-dependencies.txt`) had it. They name it since the user confirmed ADR-048 on 30 November 2026.
- **README row 040's checks say "open question 1 is formally still open".** ADR-054 closed it on 27 November.
- **ADR-058 and README row 064 name tests that release 3 deleted** (`AccountWithoutCountryIT`, `AccountWithoutCountryInvoiceIT`). They existed and passed at `release-2` (§6).

### 3.3 Bugs found during the slice

All were found in review and fixed before merge. Each fix has a test.

| Bug | Found by | Fixed |
|---|---|---|
| A declined upgrade could never be retried in its period | #95 review 1 | ADR-057 (4439fea) |
| The upgrade credit could exceed what the period invoice billed. The money was taken, then completion failed on every retry | #95 review 1 | b465093 |
| Two upgrades at the same time: check-then-act. The loser returned as if charged | #95 review 1 | Named index `upgrade_intent_one_open_per_period_invoice` (f6eb0e2) |
| A charge whose plan did not change still issued documents | #95 review 1 | REFUND_DUE (4439fea) |
| Renewals were prorated by the account's billing day | #95 review 1 | Only a first period is prorated (b465093) |
| A TRIAL subscription never renewed. A CANCELLING one never ended | #95 review 1 | 43d1252 |
| V55 and V52 broke a rolling deploy | #95 review 1 | ADR-058 |
| A false decline corrected to a success was ignored: charged, nothing given, possibly charged twice (D2) | #95 review 2 | ADR-061 (9db7257) |
| A refund due raised no alert | #95 review 2 | ADR-062 (310dc58) |
| A zero-total draft published two events with sequence 1 | #96 review 1 | b71214d |
| Permanent tax errors were retried for ever, with nothing paging | #96 review 1 | `TaxQuoteRefusedException` (a620c2e) |
| Some tax-adapter failures skipped the draft path | #96 review 1 | a620c2e |
| A tax rate with no percent was quoted at 0% | #96 review 1 | f7a5b36 |
| The previous release could not read a DRAFT invoice | #96 review 1 | ADR-058, `InvoiceStatusConverter` |
| No alert during a tax outage | #96 review 1 | ADR-052 (#97) |
| An account without a country got no invoice in release 2 | #99 review | ADR-064 (abb9691) |
| An upgrade's credit with VAT could exceed what was left, after the charge | #97 review 1 | ADR-060 (92b6093) |
| An upgrade could ask Payment for zero or less | #97 review 1 | 92b6093 |
| A race loser charged its own new quote, not the stored one | #97 review 1 | 3f470a8, 92b6093 |
| `/admin/flags/` answered 404 | #97 review 1 | 628ba9f |

**One failure in CI was not a bug in the slice.** `AccessRecoveryIT.aReadingThreadThatEndsBreaksLiveness` failed once on #97. The `ThreadEnds` error it throws on purpose escaped the test. It passed on its one re-run with no Access change since its last green run. This report does not establish its root cause (§4.1).

## 4. Open questions and suggested new decision records

### 4.1 Open questions

| Question | Note |
|---|---|
| **No refund command.** A refund due is made in the provider's dashboard and recorded by hand (`upgrade-refund-due.md`) | `UpgradeRefundDue` is a ticket. A refund command needs a Payment API that Payment does not have |
| **No endpoint records a missing country.** Release 3 needs every account to have one. The runbook records it with a reviewed SQL `UPDATE` | Only accounts opened by the previous release during release 1's rollout lack one, so it is a short list, but a hand-written database change |
| **The flags change log has no actor.** The staff user appears only in an application log line, and removing a flag discards its history (ADR-053) | A follow-up, as ADR-053 says |
| **D12 (Saudi Arabia, SAR, 15% VAT) is not shown end to end.** The SA rate is in the default settings and in unit tests (`AclTaxRatesTest`, `InvoiceTest`, `TaxQuoteFlowTest`, `TaxPropertiesTest`). `TaxInvoiceIT` covers AE and US, but no test signs up a Saudi account on a SAR price list | Suggested: one acceptance test for D12 |
| **`AccessRecoveryIT.aReadingThreadThatEndsBreaksLiveness` is timing-dependent** | It failed once and passed on re-run (§3.3). The test should be made deterministic before it fails a merge |
| **The rolling-deploy guarantees of releases 1 and 2 were never exercised** (§3.1, 1) | As in Slice 3 (§6, ADR-033): no test runs the previous release against the new schema |

### 4.2 Proposed records

None are proposed. Every record from ADR-040 to ADR-065 is in the decisions table. Their status lines differ:
- ADR-040 to 045 say only "Accepted".
- ADR-046 to 065 say "confirmed by Waleed Arafa". ADR-058 says "Waleed Arafa, option A", the user's own choice of an option.
- ADR-046 to 053 said "taken by delegation" until the user confirmed them on 30 November 2026 (§4.3, 1).

### 4.3 Suggested decisions

1. **Confirm or revisit ADR-046 to ADR-053**, all "taken by delegation". **Done: the user confirmed all eight on 30 November 2026 (#100):**
   - 046: several live subscriptions;
   - 047: dated offer versions;
   - 048: the `flags` module, which widens the module graph and needs approval under rule 1;
   - 049: the flags snapshot;
   - 050: tax;
   - 051: upgrade tax;
   - 052: the stuck-tax alert;
   - 053: the flags admin API and the `billing:admin` scope.

   design.md §3 and CLAUDE.md rule 1 now name `flags`.
2. **A refund command in Payment**, so that a refund due is made and recorded by Tally (§4.1).
3. **An account endpoint to record a missing country**, for the staff, or a decision that the runbook's SQL is enough.
4. **An actor on flag changes** (ADR-053's follow-up).
5. **A rehearsal of release sequencing**: deploy `release-1`, then `release-2` with an instance of release 1 still running, before the first real production release.

## 5. Fitness functions added

| Check | What it fails | Since |
|---|---|---|
| Pinned module graph (`module-dependencies.txt`) with `flags` | A module depending on another outside the graph. It now holds `flags: shared, platform` and `offers → flags` | #95 |
| F8 `F8InwardDependenciesTest`, extended to `flags` | `flags`'s domain depending on its application layer or an adapter | #95 |
| Pinned events: `CreditNoteIssued` | Renaming or moving the event class | #98 |
| `TaxQuoteStuck` with promtool firing and quiet tests | An item retrying over an hour without a page, or a page for one that does not | #97 |
| `UpgradeRefundDue` with promtool firing and quiet tests | A refund due with no ticket | #98 |
| F14 (`F14AlertRulesAgreeIT`), unchanged, now covering both rules | Their metrics not exported; a page alert with no firing or quiet test | #97, #98 |
| `ContractIT` over the ten flags admin operations; `AccessContractIT` over `access-openapi.yaml`'s partner notice | An admin or partner endpoint not in its contract, or an answer that does not conform | #97 |
| Named guards: `upgrade_intent_one_open_per_period_invoice`, `upgrade_intent_closed_reason`, `account_country` | Two open upgrade intents for one period invoice; an unknown closure; a country that is not two letters | #98, #95 |
| `V63_1` (a migration that refuses) | Release 3 starting while an account has no country | #99 |
| `DocumentIdentityTest` (golden IDs) | A change to how adjustment invoice and credit note IDs are made (ADR-054) | #97 |

## 6. Audit of the decision records this slice touched

The audit compares each record's "Checked by" column in `docs/architecture/v2/README.md` with the code on `main` at 1321a79. A check counts only if the test exists.

| Record | Checked by (README) | In the code | Gap |
|---|---|---|---|
| ADR-009 (expand and contract) | — | ADR-058's three releases; `DraftInvoiceReadIT`, `InvoiceStatusConverterTest`, `AccountCountryGuardIT` | **Never run against a previous release** (§3.1, 1). ADR-063 renamed an applied migration |
| ADR-016 (envelope; add-only; UNKNOWN) | — | `CreditNoteIssued` pinned; `InvoiceStatus` UNKNOWN read by a converter; `ZeroTotalDraftIT` (versions 1 and 2) | None |
| ADR-019, ADR-027 (idempotency) | AT-13; `SignUpRecoveryIT`; `ContractIT` | Flags admin operations take an `Idempotency-Key`, with a country normalised before the fingerprint; ADR-045's sign-up identity (`SubscriptionApiIT`) | Partner notices are exempt (ADR-059, confirmed) |
| ADR-032 (authentication; staff roles later) | — | `/v1/admin/**` requires `SCOPE_billing:admin` (`FlagsAdminApiIT`) | None. The staff role is ADR-053's, confirmed by the user |
| ADR-033 and ADR-034 (the access feed and its contract) | — | `contracts/access-facts/v1/` unchanged; partner bundles arrive at Access by another path (ADR-056) | None |
| ADR-040 | `UpgradeIT` | Exists | **Row says "open question 1 is formally still open"; ADR-054 closed it** |
| ADR-041, 042, 044 | `UpgradeIT` | Exists | None |
| ADR-043 | "WAR-64" | `FirstPeriodTest`, `PeriodPriceTest` exist | **The column names a ticket, not a test** |
| ADR-045 | `SubscriptionApiIT` | Exists | None |
| ADR-046 | `SignUpApiIT`, `SubscriptionApiIT`, `InvoiceAdjustmentIT` | Exist | None (confirmed 30 November 2026) |
| ADR-047 | `OfferTest`, `OffersApiIT` | Exist | None (confirmed 30 November 2026) |
| ADR-048 | `FlagTest` | Exists; the pinned graph has `flags` | None. design.md §3 and CLAUDE.md rule 1 name `flags` since the confirmation |
| ADR-049 | `FlagPersistenceIT` | Exists | None (confirmed 30 November 2026) |
| ADR-050 | `InvoiceTest`, `AclTaxRatesTest`, `TaxQuoteFlowTest`, `TaxInvoiceIT`, `TaxOutageIT`, `ZeroTotalDraftIT` | Exist | D12 not shown end to end (§4.1) |
| ADR-051 | `UpgradeIntentTaxTest`, `UpgradeTaxIT` | Exist | None (confirmed 30 November 2026) |
| ADR-052 | `HealthMetricsIT`, `tally.rules.test.yml`, `F14AlertRulesAgreeIT` | Exist; also `TaxQuoteStuckIT` | None (confirmed 30 November 2026) |
| ADR-053 | `FlagsAdminServiceTest`, `FlagsAdminApiIT`, `ContractIT` | Exist | None (confirmed 30 November 2026) |
| ADR-054 | `DocumentIdentityTest`, `UpgradeIT` | Exist | None |
| ADR-055 | `FlagsAdminScreenIT`, `FlagsAdminApiIT` | Exist | None |
| ADR-056 | `PartnerNoticeTranslatorTest`, `PartnerNoticeEndpointIT`, `AccessContractIT` | Exist; also `PartnerBundleIT`, `AccessRulesBundleTest` | None |
| ADR-057 | `UpgradeIT`, `UpgradeCommandTest`, `UpgradeCompletionTest` | Exist | None |
| ADR-058 | "review of #95 finding 7, #96 finding 5" | The record names `AccountWithoutCountryIT`, `DraftInvoiceReadIT`, `InvoiceStatusConverterTest` | **`AccountWithoutCountryIT` was deleted by #99**; it exists only at `release-2`. The column names reviews, not tests |
| ADR-059 | `PartnerNoticeEndpointIT` | Exists | None |
| ADR-060 | `UpgradeIntentTaxTest`, `UpgradeCommandTest`, `UpgradeIntentTaxPersistenceIT` | Exist | None |
| ADR-061 | `UpgradeIT`, `UpgradeCompletionTest` | Exist | None |
| ADR-062 | `RefundsDueMetricsIT`, `F14AlertRulesAgreeIT`, `tally.rules.test.yml` | Exist | No refund command (§4.1) |
| ADR-063 | "migration file names" | Flyway's default ordering runs in every integration test | **No test names it**; the check is Flyway refusing an out-of-order version |
| ADR-064 | `TaxQuoteFlowTest`, `AccountWithoutCountryInvoiceIT` | `TaxQuoteFlowTest` exists | **`AccountWithoutCountryInvoiceIT` was deleted by #99**; it exists only at `release-2` |
| ADR-065 | `AccountCountryGuardIT` | Exists | None |
