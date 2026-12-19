-- V110: a resource that also answers one label below its DNS names ("*.<name>").
-- A reverse proxy on one host issues a name per app (keycloak.host.lab.example);
-- without this each app needed its own entry. Default false: no existing
-- resource starts answering more names than before.
ALTER TABLE resources ADD COLUMN dns_wildcard INTEGER NOT NULL DEFAULT 0;
