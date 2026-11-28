-- myaccess-stale-config-hint: a fingerprint of the AllowedIPs the hub last put into a
-- configuration it handed out for this peer. "Mein Zugang" compares it with what a
-- configuration would carry now. NULL = nothing issued since this column exists: no hint.
ALTER TABLE peers ADD COLUMN config_allowed_ips_hash VARCHAR(64);
