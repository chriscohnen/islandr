-- ssh-default-user: the account an SSH/SFTP port's portal link signs in as (a service
-- account such as "deploy"). A name only, never a secret. NULL = the link carries no user.
ALTER TABLE resource_ports ADD COLUMN default_user VARCHAR(64);
