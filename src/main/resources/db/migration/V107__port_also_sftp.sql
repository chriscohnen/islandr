-- port-also-sftp: an SSH port may also be offered as an SFTP link in "Mein Zugang" (SFTP rides on
-- SSH, so it is one port and one firewall opening). 0 = no.
ALTER TABLE resource_ports ADD COLUMN also_sftp INTEGER NOT NULL DEFAULT 0;
