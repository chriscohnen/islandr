-- acme-dns-challenge-delegation: name the DNS-01 record is written under when _acme-challenge.<domain>
-- is a CNAME into a zone of its own. NULL = write _acme-challenge.<domain> itself.
ALTER TABLE settings ADD COLUMN acme_dns_challenge_name TEXT;
