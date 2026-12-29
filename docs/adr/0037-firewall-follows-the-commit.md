# ADR-0037 — A change is saved first, the firewall follows after the commit

- **Status:** Accepted
- **Date:** 2026-12-29
- **Deciders:** Christian Cohnen
- **Supersedes / amended by:** —

## Context

Every change that shapes the ruleset rebuilt it and ran `nft` before the request was answered, inside the transaction that saved the change. On a busy or small machine `nft` takes seconds, and up to 10 seconds per call before Islandr gives up on it. Two things followed:

- The admin looked at "Saving …" until `nft` was done.
- SQLite has one writer, and an open transaction holds up everybody else's commit. While `nft` ran for one change, other saves on the hub waited too, and after 3 seconds they failed.

The result of the wait was thin. An apply that fails has never undone the change: the database is the source of truth, the previous ruleset stays active, and the console shows the failure ([ADR-0003](0003-nftables-replaces-ufw.md)). So the admin waited for an answer the response did not even contain.

## Decision

**A change is saved first. The firewall follows right after the commit, in the background.**

- The request is answered once the change is committed. One worker thread then reads the grants in a short transaction of its own, runs `nft` with **no transaction open**, and records the outcome in a second short transaction.
- Changes that arrive while the worker is busy are applied together in the next run. Each run reads the current state, so nothing is lost and an older ruleset can never overtake a newer one.
- A transaction that rolls back applies nothing.
- **Database transactions run one at a time, in the order they ask.** SQLite refuses a transaction that has read and then wants to write while another one is writing, at once and whatever busy timeout is set. With the worker writing down each outcome, the next change would regularly hit exactly that moment. Islandr is the only program on its database, so a queue inside the process is enough. In return, no transaction may wait for something slow: `nft`, an identity provider and any other web request come before or after it, never inside. A transaction that has waited 10 seconds goes ahead without its turn, so that a stuck one cannot stop the hub. The hub's DNS answers only read and do not queue, so a long import does not silence them.
- The Firewall page shows "Applying …" until the worker is done. `GET /api/v1/firewall` carries the same as `applying`, for scripts that need to wait.
- A ruleset that `nft` refuses is reported as before: status "failed", the message from `nft`, an audit entry, the webhook. The old ruleset stays active as a whole; Islandr never applies parts of the new one. Nobody is waiting for the outcome any more, so the failure is also shown on every admin page, and every hour Islandr tries again and repeats the webhook if it still fails. Any other error, such as a locked database, is reported the same way and tried again after 30 seconds.
- Start, resync and the reconcile after a proxy outage still wait for the outcome, because they need it.

**When a withdrawal counts.** Before: when the request was answered. Now: when the worker is done, normally a fraction of a second later. Disabling or deleting a peer is not affected: the peer leaves the WireGuard interface before the request is answered.

## Alternatives considered (Pugh Matrix)

Baseline: **apply inside the request** (as before).

| Criterion | Apply inside the request (baseline) | After the commit, in the background (decision) | After the commit, the request waits | Inside the request, with a shorter `nft` limit |
|---|---|---|---|---|
| Saving is quick even when `nft` is slow | 0 | +1 | 0 | +1 |
| A slow `nft` does not hold up other saves | 0 | +1 | +1 | 0 |
| A withdrawal has taken effect when the request is answered | 0 | -1 | 0 | -1 |
| Many changes in a row cost few `nft` runs | 0 | +1 | 0 | 0 |
| Works on a slow machine at all | 0 | 0 | 0 | -1 |
| Little to build and to explain | 0 | -1 | -1 | 0 |
| **Total** | **0** | **+1** | **0** | **-1** |

Reading: waiting after the commit is the closest rival. It frees the database but leaves the admin in front of "Saving …", which was the complaint. A shorter limit turns a slow apply into a failed one, and a withdrawal that failed is worse than one that comes a second later.

## Consequences

**Positive**

- Saving takes as long as the database needs, whatever `nft` does.
- A bulk change or an import causes one or two applies instead of one per step.
- A failed apply shows up in one place, whoever caused it.
- Changes that arrive at the same moment, from several people or scripts, are saved one after the other instead of one of them failing.

**Negative**

- The answer to a change no longer means that the firewall has it. A script that changes a grant and tests the connection at once has to wait for `applying: false`.
- Creating a peer is no longer undone when the firewall step hits an unexpected error. The peer stays, the error is shown, and the next try completes it.

**Risks created**

- **R-206** — Between commit and apply the old ruleset is still active. If the process dies in that window, a withdrawn grant stays open until Islandr starts again.

## References

- `RulesetService`, `FirewallBootstrap`, `TransactionQueue`
- [ADR-0003](0003-nftables-replaces-ufw.md), [ADR-0035](0035-sqlite-is-the-only-database.md), [ADR-0036](0036-revocation-ends-running-connections.md)
- [arc42 chapter 11](../arc42/11-risks-and-technical-debt.md) — R-202, R-206
