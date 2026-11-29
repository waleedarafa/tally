# ADR-063. Migration versions follow the order of the releases

**Status:** Accepted (confirmed by Waleed Arafa, 2026-11-29), 29 November 2026 (found while fixing review 2 of #95).

## Context

ADR-058 ships three releases: release 1 (#98, #95), release 2 (#96, #97), release 3 (#99). The migrations were numbered in the order they were written, not the order they ship:

| Release | Migrations before this record |
|---|---|
| 1 | V53, V54, V55, V56, **V61** |
| 2 | V57, V58, V59, V60, V62 |
| 3 | V63, V64 |

Flyway runs with its defaults here (`outOfOrder` false, validate on migrate). Once release 1 has applied V61, release 2's V57 to V60 are lower than the highest applied version: Flyway marks them ignored and fails validation, so no release-2 instance would start. The tests never see it, because each test database applies every migration at once.

## Decision

- V61 (`upgrade_intent_one_open_per_period_invoice`, ADR-057) is renamed **V53_1**. Its content does not change. It ships with #98, where its code now is.
- The refund column of ADR-062 is **V53_2**, also on #98.
- Every later migration keeps its number: release 2 is V57 to V60 and V62, release 3 is V63 and V64, each above everything the release before it applied.
- A migration added from now on takes a version above every migration of the releases before its own.

Nothing is deployed (ADR-058), so the rename changes no applied migration. ADR-057's text, which names V61, is not edited; the README row notes the new name.

## Consequences

- Each release applies only migrations above the previous release's highest, with Flyway's defaults.
- #98 merged and deployed alone also migrates cleanly; #95 then adds V54 to V56, all above V53_2.

## Rejected

- `spring.flyway.out-of-order: true`: it would hide a real ordering mistake in a later release, and the order in which migrations run would then differ between a fresh database and production.
