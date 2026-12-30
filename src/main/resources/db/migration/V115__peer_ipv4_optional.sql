-- V115 (#86, BR-048): a peer needs at least one address, and that one may be IPv6.
--
-- Drops NOT NULL in place. The table is not rebuilt: peer_daily_activity, peer_schedules and
-- peer_self_shares point here with ON DELETE CASCADE, and dropping the old table would take their
-- rows along (what V39 did to resources). The unique index stays; it allows any number of NULLs.
ALTER TABLE peers ALTER COLUMN assigned_ip DROP NOT NULL;

-- V30 added assigned_ip6 without the unique index its IPv4 counterpart has. The API refuses an
-- address that is taken, but two requests at the same moment, or an imported file, could still give
-- one out twice. WireGuard routes an address to one key only, so the second peer never had a working
-- one: the older peer keeps it. Everybody still has their IPv4 address at this point.
UPDATE peers SET assigned_ip6 = NULL WHERE assigned_ip6 = '';
UPDATE peers SET assigned_ip6 = NULL
 WHERE assigned_ip6 IS NOT NULL
   AND EXISTS (SELECT 1 FROM peers o
                WHERE o.assigned_ip6 = peers.assigned_ip6
                  AND (o.created_at < peers.created_at
                       OR (o.created_at = peers.created_at AND o.id < peers.id)));
CREATE UNIQUE INDEX ix_peers_assigned_ip6 ON peers (assigned_ip6);
