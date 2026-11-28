-- entra-auto-disable: an account blocked or deleted in Entra ID is switched off here too.
-- The object id is what Microsoft Graph looks an account up by; the sign-in subject is per app
-- and useless for it. Everything below is off until an admin turns the sync on.
ALTER TABLE users ADD COLUMN oidc_object_id VARCHAR(36);

ALTER TABLE oidc_providers ADD COLUMN sync_account_status INTEGER NOT NULL DEFAULT 0;
ALTER TABLE oidc_providers ADD COLUMN sync_interval_minutes INTEGER NOT NULL DEFAULT 5;
ALTER TABLE oidc_providers ADD COLUMN last_sync_at TIMESTAMP;
ALTER TABLE oidc_providers ADD COLUMN last_sync_status VARCHAR(16);
ALTER TABLE oidc_providers ADD COLUMN last_sync_message VARCHAR(500);
ALTER TABLE oidc_providers ADD COLUMN last_sync_disabled INTEGER NOT NULL DEFAULT 0;
