# Tally: standing instructions for the coding agent

Tally is a subscription billing system built as a learning project, modelled loosely on Kill Bill.
Architecture work happens outside this repository. Your job is to implement it faithfully, and to report back where reality differs from the design.

Decision records are cited as `ADR-NNN` for the second design (`docs/architecture/v2/README.md`) and `FR-NNN` for the archived first run (`docs/architecture/archive/first-run/`). The two logs reuse numbers for different decisions, so always use the prefix. Slice 1 briefs and reports were written before the archive and use ADR-NNN for first-run records. Cite a decision record by its number only. Never write its status (proposed, accepted) in code, tests or comments: the status lives in docs/architecture/v2/README.md and changes; a comment that copies it goes stale. A driver is cited as Dn from v2 drivers.md; a first-run driver only as FR-Dn.

## Read first
- `docs/architecture/v2/README.md`: the decision log of the second design, and what happened to every first-run record.
- `docs/architecture/v2/drivers.md`: the drivers. Numbering differs from the first run.
- `docs/architecture/v2/design.md`: contexts, invariants, the dependency graph, public APIs and events, state machines, Money, the REST contract.
- `docs/architecture/v2/design-record.md`: the full Design Record: every step's reasoning, the options compared and why the others were rejected. Read the section a task's decision comes from. Do not edit it: it is a snapshot, refreshed from the record's document.
- `docs/briefs/slice-N.md`: the scope of the current slice. Slice 5 (plan changes, billing flags and tax) had no brief; its report is `docs/briefs/slice-5-report.md`. The next slice's brief is not written yet.
- `contracts/access-facts/v1/`: the message billing sends to Access, and the fields Access reads (ADR-034).
- killbill-wiki (separate repository): how Kill Bill solves the same problems, with path:line citations. Use it to compare, not to copy. Claims marked 'inference' must be verified before relying on them.

## Stack (FR-039)
Java 25, Spring Boot 4, Spring Modulith 2, Maven wrapper, PostgreSQL, Flyway, Testcontainers, ArchUnit.
Before adding any other dependency, or if unsure which version is compatible with Spring Boot 4, check the official documentation. Do not guess versions or APIs. If no compatible version exists, stop and report.

## Architecture rules (never break these)
1. **Modules.** One top-level package per context under `com.tally`: `shared`, `platform`, `account`, `flags`, `offers`, `subscription`, `invoicing`, `payment`, `collections`, `accessfeed`. `platform` holds queue, job and idempotency-key infrastructure, and no business logic (FR-027, extended in Slice 1R PR-9b). The dependency graph is `design.md` §3, pinned in `architecture/module-dependencies.txt`; never widen it without approval (FR-040). Public API classes sit in the module's base package. Everything else sits in subpackages. Each module declares allowed dependencies in `package-info.java` (FR-003, Design Record §10). Access is a second deployable in `access/`, base package `com.tallyaccess`; it never depends on billing code (F7).
2. **Data.** Each module owns one PostgreSQL schema. No module reads or writes another module's tables. No JPA relations between modules: refer by ID only.
3. **Payment knows nothing about invoices.** Nothing in `payment` imports from `invoicing` (R1).
4. **Time.** Inject `java.time.Clock`. Never call a no-argument `now()` or `System.currentTimeMillis()` outside the clock configuration.
5. **Scheduled work.** Use the shared queue infrastructure: per-module queue tables claimed with `FOR UPDATE SKIP LOCKED`, a reaper, and a business unique constraint. Never use `@Scheduled` directly (FR-017, ADR-003).
6. **No transaction open during an HTTP call to the provider.** Write the attempt and its key, commit, call, then record the result (FR-005, ADR-004).
7. **Events.** Additive changes only. Never rename or move an event class. Every event carries an event ID, occurrence time and account ID. Consumers must handle enum values they do not know. Listeners must be safe when duplicates arrive **at the same time**: use a unique constraint, an atomic insert or an optimistic lock, never "check, then act" (FR-009, FR-028, ADR-016). Resubmission handles one publication at a time; a failure is isolated (ADR-016). An added event field is a reference type, may be null, and has no non-null check in the constructor: an event stored before the field existed must still be read. A reader treats a missing value as 'not known', never as a default. A missing sequence means 'order not known', not 'older': during a rolling deploy the previous release still publishes events without it (FF-13). A listener is pinned like an event class: renaming or moving a listener method orphans its pending publications, which are stored with the listener's identity. To move one, deploy the new listener first, wait until the old one has no incomplete publications, then remove it (Slice 1R PR-10). A message to the log is add-only too. `contracts/access-facts/` holds the schema and what Access reads. Change the contract files in the same commit as the code.
8. **Every background job reports health:** last success time and waiting work (FR-023).
9. **Payments.** Payment outcomes are succeeded, declined, technical failure or unknown. Only a decline starts Collections. Unknown is resolved by key, never retried. A SENT attempt older than the timeout is unknown (ADR-013, ADR-018, ADR-026).
10. **Money** is `shared.Money`: amount in minor units (`long`) plus ISO currency. No `double` anywhere near money. `Money.times(Ratio)` is the only place rounding happens: half up. Use `allocate` to split (ADR-017).
11. **Duplicate protection lives in business tables.** A queue key is never the only guard: queue rows are deleted after the retention period (FR-037). A duplicate guard names the fact it guards: name the constraint, and treat any other failure as a failure, never as a duplicate.
12. **The fake provider is a model of a real one.** Any new behaviour that depends on how a provider acts must be listed in `fake-provider/CONTRACT.md`.
13. **Idempotency over REST.** Every request that changes state over REST requires an `Idempotency-Key` (ADR-019), handled by the platform's `IdempotentEndpoints`, with one key table per module.
14. **Inside layout.** Inside `offers`, `subscription`, `invoicing` and `payment`, the domain package imports no Spring and no adapter; `jakarta.persistence` annotations are allowed (Design Record §10 C). Port methods use business names (`dueForReconciliation(now, limit)`, `issuedBetween(from, to)`, `add(subscription)`). Spring Data names stay in `adapter.persistence`, behind a default method, as `JpaCollectionRequests.addIfAbsent` does over `insertIfAbsent`.
15. **The access feed.** For one account, one send at a time; each send carries the current facts. Each send is a Kafka transaction of its own, committed only once the broker acknowledges it; Access reads committed messages only. Access applies a message only if its sequence is higher. No personal data in a message (F15). The relay's send is the one allowed exception to rule 6: it holds the account's row lock, and one database connection, while it calls the log, because that lock is what keeps one account's sends in order. It is bounded: one connection for each relay worker, the workers stay few, and the lock is held at most about three times the send timeout (16 s with the defaults) (ADR-033).
16. **Every request is authenticated, and acts only for the caller's account.** Billing accepts a request only with a valid token from the identity provider: signature, issuer, audience and expiry are checked by Tally itself, the expiry on the injected `Clock` (rule 4). The token's subject is the user; `account` keeps the one link from a user to an account. A request for another household's account, subscription or payment answers 404, never 403, and changes nothing. Access answers only a service token with its audience and scope; a household's token gets 403. Idempotency keys belong to the caller. The health and metrics endpoints stay open, on the separate management port (ADR-032; Slice 4 brief).

## How to work
- `main` is the trunk. Work on a short-lived branch and merge through a pull request (FR-038, ADR-008).
- Before acting on a decision the user pastes, post it verbatim as a comment on the PR it concerns, so the repository holds the decisions themselves.
- Write the acceptance test for a scenario before its implementation, where practical.
- Run `./mvnw verify` before every commit. It runs unit, integration and fitness-function tests. `./mvnw verify` must report BUILD SUCCESS with tests run before a commit is pushed; a failure at the Java version check is a failure, not a pass. The build needs JDK 25; cloud sessions get it from `.claude/hooks/session-start.sh`.
- Small commits, each leaving the build green.
- Prefer the simplest code that satisfies the scenario. Do not build for later slices.

## Stop and ask, instead of deciding, when
- A task would change a module's allowed dependencies.
- A task conflicts with an Accepted decision record. Never edit an accepted record's decision text. Describe the conflict.
- A library behaves differently from what a decision record assumes (this is what the spikes look for).
- A scenario's response measure cannot be met.

## Report at the end of each slice
Write `docs/briefs/slice-N-report.md` with:
1. What was built, per acceptance test, with pass or fail.
2. Spike findings, with evidence (test names, logs).
3. Every deviation from the brief or the decision records, and why.
4. Open questions and suggested new decision records.
5. Fitness functions added.
6. An audit of every decision record the slice touched: does its Compliance section describe a check that exists in the code? List each gap. Never claim a check that is only planned.
