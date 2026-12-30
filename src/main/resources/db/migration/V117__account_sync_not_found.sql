-- google-auto-disable: how many linked users the last comparison found no account for. They are
-- left alone, and the Identity page has to say so instead of reporting everyone in order.
ALTER TABLE oidc_providers ADD COLUMN last_sync_not_found INTEGER NOT NULL DEFAULT 0;
