-- Release 3 (ADR-065): refuse to migrate while any account has no country; V64 then never guesses one. Runbook: release-3-accounts-without-country.md
DO $$
DECLARE
    n INTEGER;
BEGIN
    SELECT count(*) INTO n FROM account.account WHERE country IS NULL;
    IF n > 0 THEN
        RAISE EXCEPTION '% accounts have no country (ADR-065): record each real country first, see docs/runbooks/release-3-accounts-without-country.md', n;
    END IF;
END $$;
