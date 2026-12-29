# ADR-0036 — Withdrawing access ends running connections

**Status:** Accepted
**Date:** 2026-12-29
**Deciders:** Christian Cohnen
**Relates to:** [ADR-0003](0003-nftables-replaces-ufw.md) (ruleset as a full, atomic replacement), [ADR-0011](0011-process-privilege-model.md) (what the service may run as root)

## Context

The forward chain accepted every packet of an `established` connection before it looked at a single grant. That is the usual shape of a stateful ruleset, and it has a consequence an access-management tool cannot shrug off: withdrawing a grant only stopped *new* connections. An open RDP or SSH session ran on until somebody closed it, whether the grant was removed, had expired, or belonged to a reservation that had ended. A capacity-limited port could read "free" while the previous session still held it.

This was recorded as R-201 and accepted for 1.7.0. The candidate fix was to run `conntrack -D` for each withdrawn pair.

## Decision

**A connection is accepted without a grant check only while it carries the connection mark of the current grants.** Every grant rule sets that mark on what it accepts. The mark is derived from the grant rules themselves.

```
ct state related accept
ct state established ct direction reply ct mark 0x00000001 drop
ct state established ct direction reply accept
ct state established ct mark 0x5f3a91c2 accept
ct state established ct mark set 0x00000001
ct state invalid drop
iifname "wg0" ip saddr 10.8.0.5 ip daddr 10.20.0.5 tcp dport 3389 ct mark set 0x5f3a91c2 accept
```

- **Nothing changed:** the ruleset text and the mark stay the same, and an open connection takes the fourth line without touching the grants.
- **Something changed:** the mark is a new one. The next packet a client sends on an open connection runs past the grants once. If a grant still covers it, the connection gets the new mark and carries on. If none does, it keeps the mark `1`, the chain's drop policy ends it, and the second line drops the replies.
- The same rules decide about old and new connections, so the two can never disagree.

## Alternatives considered (Pugh Matrix)

Baseline: **accept `established` first** (as before).

| Criterion | Accept `established` first (baseline) | Connection mark (decision) | `conntrack -D` per withdrawn pair | Grant check on every packet |
|---|---|---|---|---|
| Withdrawal ends running connections | 0 | +1 | +1 | +1 |
| No new program or root permission ([ADR-0011](0011-process-privilege-model.md)) | 0 | 0 | -1 | 0 |
| Existing hubs get it with the update alone | 0 | +1 | -1 | +1 |
| No risk of cutting a connection that is still granted | 0 | 0 | -1 | 0 |
| Cost per packet with many grants | 0 | 0 | 0 | -1 |
| Ends one-way UDP from the server as well | 0 | 0 | +1 | 0 |
| **Total** | **0** | **+2** | **-1** | **+1** |

Reading: `conntrack -D` needs another program, another sudoers line and another proxy operation, and every installed hub would have to be changed by hand. It also needs a second computation, "which pairs were withdrawn", that has to agree with the ruleset exactly; an error there cuts someone who still has access. Checking the grants on every packet is simple and strict, but the rules are walked one by one, and an upload through a small machine with several hundred grants would pay for that.

## Consequences

**Positive**

- Removing a role grant or a direct grant, an expiry, or the end of a reservation takes effect on open sessions with the next packet the client sends.
- A connection that is still granted survives a change to other people's grants. This was checked with live TCP and UDP connections in both directions, on nftables 1.0.2.
- Native, Docker and proxy installations behave the same. No sudoers line, no package, no manual step.

**Negative**

- A withdrawn TCP session hangs until the client gives up; it is dropped, not reset.
- After every change of the grants, each open connection walks the grant rules once.
- Changing a resource's address or port ends the sessions to the old one.

**Risks created**

- **R-204** — Islandr writes the whole connection mark on connections it accepts from the tunnel. Other software on the hub that keeps its own value there, such as policy routing across two uplinks, loses it for those connections.

**Changes**

- **R-201** shrinks to one remaining case: a UDP stream the server keeps sending while the client stays silent. The client's silence means no packet is ever checked against the new grants. Protocols that answer (RDP over UDP, QUIC, voice) end like TCP.

## References

- `RuleBuilder.establishedRules`, `RuleBuilder.markAccept`
- [arc42 chapter 11](../arc42/11-risks-and-technical-debt.md) — R-201, R-204
