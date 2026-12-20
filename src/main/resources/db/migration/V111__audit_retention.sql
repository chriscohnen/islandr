-- audit-retention: how long audit entries are kept. 0 = forever (the default).
-- Replaces the admin-triggered purge: the log shrinks only by this rule.
ALTER TABLE settings ADD COLUMN audit_retention_days INTEGER NOT NULL DEFAULT 0;
