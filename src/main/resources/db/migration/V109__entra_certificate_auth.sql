-- entra-cert-auth: the hub can sign in to Microsoft Entra ID with a certificate instead of a
-- client secret. The secret stays usable; auth_method says which one is sent. The private key
-- never leaves the hub; the second slot holds the replacement while both certificates are
-- registered in Entra, so a renewal needs no outage. Only the Microsoft row uses any of it.
ALTER TABLE oidc_providers ADD COLUMN auth_method VARCHAR(16) NOT NULL DEFAULT 'secret';
ALTER TABLE oidc_providers ADD COLUMN cert_pem TEXT;
ALTER TABLE oidc_providers ADD COLUMN cert_key_pem TEXT;
ALTER TABLE oidc_providers ADD COLUMN cert_not_after TIMESTAMP;
ALTER TABLE oidc_providers ADD COLUMN next_cert_pem TEXT;
ALTER TABLE oidc_providers ADD COLUMN next_cert_key_pem TEXT;
ALTER TABLE oidc_providers ADD COLUMN next_cert_not_after TIMESTAMP;
