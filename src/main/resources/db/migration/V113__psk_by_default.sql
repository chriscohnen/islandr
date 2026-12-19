-- psk-default-on: new devices get a pre-shared key unless the admin turns this off.
ALTER TABLE settings ADD COLUMN psk_by_default INTEGER NOT NULL DEFAULT 1;
