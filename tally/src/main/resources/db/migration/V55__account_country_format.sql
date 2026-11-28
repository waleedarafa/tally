-- WAR-66 (ADR-010, ADR-058): V54 added country as a nullable column and backfilled every existing row to 'US'.
-- This release is expand-only: the previous release inserts accounts without country (its Account constructors and
-- POST /v1/accounts do not write one), so the column stays nullable through the rolling deploy. A NULL country passes
-- the check below, so the previous release can still insert; NOT NULL comes in a later release after NULLs are
-- backfilled (ADR-058). This release checks the format only, so a bad value cannot be written once it is deployed.
ALTER TABLE account.account ADD CONSTRAINT account_country CHECK (country ~ '^[A-Z]{2}$');
