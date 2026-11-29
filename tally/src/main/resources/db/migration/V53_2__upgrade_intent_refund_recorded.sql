-- ADR-062: a refund due is recorded once made in the provider's dashboard. Additive (ADR-009).
ALTER TABLE invoicing.upgrade_intent ADD COLUMN refund_recorded_at TIMESTAMPTZ NULL;
