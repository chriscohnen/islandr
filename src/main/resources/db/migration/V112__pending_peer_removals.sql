-- peer-kernel-drift: keys Islandr has dropped from its database but could not
-- take off the WireGuard interface (proxy down, wg error). Retried until the
-- removal succeeds. Only keys Islandr itself once set land here, never foreign peers (ADR-0030).
CREATE TABLE pending_peer_removals (
    public_key TEXT PRIMARY KEY,
    created_at TIMESTAMP NOT NULL
);
