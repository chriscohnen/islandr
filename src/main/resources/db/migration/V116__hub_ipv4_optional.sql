-- V116 (#86, BR-049): a hub needs at least one tunnel subnet, and that one may be IPv6.
-- That one of the two is there is checked when the settings are saved and when a file is imported.
ALTER TABLE settings ALTER COLUMN wg_subnet DROP NOT NULL;
