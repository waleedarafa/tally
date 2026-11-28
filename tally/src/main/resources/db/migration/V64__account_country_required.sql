-- Release 3 (ADR-058): deploy only after release 1 (#98, #95) and release 2 (#96, #97) are live; every running release writes country.
-- An account the previous release opened without a country is backfilled to 'US', as V54 backfilled existing rows.
UPDATE account.account SET country = 'US' WHERE country IS NULL;
-- contract: release 2 (#96, #97) and release 1 (#98, #95) always write a country; the previous release no longer inserts accounts without one.
ALTER TABLE account.account ALTER COLUMN country SET NOT NULL;
