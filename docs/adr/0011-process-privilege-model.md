# ADR-0011 — Process privilege model: unprivileged user + scoped sudo for nft and wg

**Status:** Accepted — the Docker variant below is superseded by [ADR-0012](0012-docker-socket-proxy.md) since 0.11.0
**Date:** 2026-06-06
**Deciders:** Christian Cohnen

## Context

Islandr must call two privileged CLI tools at runtime:

- `nft` — to atomically reload the `inet islandr` nftables table (ADR-0003)
- `wg` — to add, update and remove WireGuard peers on the hub interface

Both tools require `CAP_NET_ADMIN`. The naive deployment runs the islandr process as `root` or with a full `CAP_NET_ADMIN` grant on the binary. Either approach violates the principle of least privilege: a compromised islandr process would have unrestricted access to all network interfaces, all firewall tables, routing, and — if running as root — the entire filesystem.

The risk is real. islandr is reachable from the internet (it serves the admin console and the OIDC callback). A remote-code-execution vulnerability in the Quarkus HTTP layer, the Jackson deserialiser, or any library in the dependency tree would hand an attacker full root access to the hub VM.

The same concern applies to the Docker deployment: granting `--cap-add NET_ADMIN` to the container gives the container process that capability across all network namespaces visible to it. `--network host` (required for WireGuard to work) makes the exposure even wider.

## Decision

Islandr runs as a **dedicated unprivileged system user** (`islandr`, no login shell, no sudo by default). The two privileged tools are made available through **scoped `sudoers` rules** that allow exactly the commands islandr needs — nothing else.

### Unprivileged user

```
# /etc/systemd/system/islandr.service (excerpt)
[Service]
User=islandr
Group=islandr
```

The `islandr` user:
- Has no password and no login shell (`/usr/sbin/nologin`)
- Owns `/var/lib/islandr/` (DB, temp files) and nothing else
- Cannot write to `/etc`, `/usr`, `/bin`, or any other system path

### Scoped sudoers rules

```sudoers
# /etc/sudoers.d/islandr
# Allow islandr to manage its own nftables table and WireGuard interface only.
# NOPASSWD because the process is non-interactive.
islandr ALL=(root) NOPASSWD: /usr/sbin/nft -c -f /var/lib/islandr/islandr-nft-*.nft
islandr ALL=(root) NOPASSWD: /usr/sbin/nft -f /var/lib/islandr/islandr-nft-*.nft
islandr ALL=(root) NOPASSWD: /usr/sbin/nft delete table inet islandr
islandr ALL=(root) NOPASSWD: /usr/bin/wg set wg0 *
islandr ALL=(root) NOPASSWD: /usr/bin/wg show wg0 dump
```

Key constraints:
- Only **nft rulesets staged in islandr's own data directory** are loadable — `RealNftablesAdapter` writes a freshly named `islandr-nft-<random>.nft` per apply rather than overwriting one fixed filename, so the grant names that pattern instead of a single path. The directory is the boundary the grant is drawing, which is why the adapter never stages into `/tmp`.
- That boundary is not airtight, and is not the load-bearing part. sudo matches command arguments with `fnmatch(3)` and no `FNM_PATHNAME`, so a `*` also matches `/` — a crafted argument can traverse out of the directory. It buys an attacker nothing: anyone able to choose that argument already runs as `islandr` and can write into `/var/lib/islandr` anyway. What the grant actually confines is the *verb* — `nft` loading a ruleset, never an arbitrary root command.
- `wg set` and `wg show ... dump` are scoped to `wg0` — not arbitrary interfaces.
  They are the only two `wg` invocations the adapter elevates; `genkey`, `genpsk`
  and `pubkey` never touch the kernel interface and run unprivileged, so they need
  no entry here at all. Two further grants were carried for a long time without a
  caller and have been removed: `syncconf` (see "Why not `wg syncconf`" below) and
  plain `wg show wg0` — every reader goes through the `dump` form.
- No wildcard `sudo ALL` is ever granted.
- `visudo -c` validates the file on deployment.
- The commands here are the ones the deployment scripts actually install ([`setup-hub.sh`](../install/setup-hub.sh), [docs/install.md](../install.md)); see [hardening.md](../install/hardening.md) for why each line looks the way it does.

### Docker variant

> **Superseded by [ADR-0012](0012-docker-socket-proxy.md) (0.11.0).** The container
> no longer gets `--cap-add NET_ADMIN` or `--network host` and carries no sudoers
> rules. It mounts the socket of `islandr-proxy`, a host helper that accepts five
> validated operations (check and load the ruleset; set, remove and read peers on
> `wg0`) and runs the same scoped `sudo` commands as the native install. Without
> the socket the container still starts, with enforcement unavailable. The text
> below is kept as the decision record of the first container design.

For the Docker deployment, the same model applies inside the container:

```dockerfile
RUN useradd -r -s /usr/sbin/nologin islandr
COPY sudoers.d/islandr /etc/sudoers.d/islandr
RUN chmod 0440 /etc/sudoers.d/islandr
USER islandr
```

The container still requires `--cap-add NET_ADMIN` and `--network host`, but the *process inside* runs as the unprivileged `islandr` user and escalates only via the scoped sudoers rules. An RCE in the HTTP layer gets a shell as `islandr`, not as `root`.

### Why not `wg syncconf`

`wg set` is incremental: it adds, updates and removes individual peers. `wg
syncconf` is convergent — it makes the interface match a config file exactly,
including removing peers the file does not list. The convergent form is the
better fit for a system whose nftables side already works that way ("generate
the ruleset, reload atomically, no drift"), and it would close a real gap: the
reconciler re-applies every peer the database knows, but never removes one that
exists on the interface and not in the database.

It is rejected anyway, on the one point that matters here. `wg(8)`'s
configuration file format requires a `PrivateKey` in the `[Interface]` section.
Islandr does not have the hub's private key — `Settings` holds only
`wgServerPublicKey` — and that is a property of this design, not an oversight.
Using `syncconf` would mean reading the private key back off the interface,
writing it to a file, applying it and deleting the file, on every reconciliation.
Today no call Islandr makes touches that key at all.

The gap can be closed without it: diff `wg show <iface> dump` against the
database and issue `wg set <iface> peer <key> remove` for what it does not know.
Same convergence, no private key, no new file format, and `set` already grants
the verb.

### WireGuard interface ownership

The `wg0` interface is created and brought up by the operator before starting islandr — with `wg-quick`, systemd-networkd, or plain `ip link`, whichever the host already uses. islandr never brings an interface up or down and is granted no privilege to do so; it only manages peer entries via `wg set`. This keeps interface creation (a rare, manual operation) separate from peer management (frequent, automated).

## Alternatives considered (Pugh Matrix)

Baseline: **unprivileged user + scoped sudoers** (the decision).

| Criterion (weight) | Scoped sudoers (baseline) | Run as root | CAP_NET_ADMIN on binary | Linux capabilities on binary |
|---|---|---|---|---|
| RCE blast radius (5) | 0 | -1 | -1 | 0 |
| Deployment simplicity (3) | 0 | +1 | 0 | -1 |
| No kernel capability exposure beyond nft/wg (4) | 0 | -1 | -1 | -1 |
| Audit trail (who called nft) (2) | 0 | -1 | -1 | -1 |
| Docker compatibility (3) | 0 | 0 | +1 | -1 |
| Works without custom kernel patches (2) | 0 | 0 | 0 | 0 |
| **Weighted total** | **0** | **−14** | **−13** | **−16** |

Notes:

- **Run as root** — simplest to deploy; unacceptable blast radius. An HTTP exploit is a full root shell.
- **CAP_NET_ADMIN on the binary** (`setcap cap_net_admin+ep`) — grants the capability to any process that executes the binary, not just to islandr. Also grants `CAP_NET_ADMIN` for *all* network operations (routing, interface creation, all tables), not just `wg0` and `inet islandr`. Not scoped enough.
- **Linux capabilities on the binary** (`cap_net_admin`, `cap_sys_admin` via ambient capabilities in the systemd unit) — possible but complex to configure correctly, particularly for child processes (`nft`, `wg`) that need to inherit the capability. Capability inheritance across `exec` is subtle and error-prone. Scoped sudoers is simpler and auditable.

## Consequences

**Positive**

- An RCE in the HTTP layer yields a shell as `islandr` — cannot write system files, cannot touch other network interfaces, cannot read root-owned secrets.
- `sudo` logs every privileged call to syslog (`auth.log`). The audit trail for firewall changes has an OS-level record independent of islandr's own audit log.
- The sudoers file is a small, reviewable artefact. An operator can read it in 30 seconds and understand exactly what islandr is allowed to do.
- Docker: the container still needs `--cap-add NET_ADMIN` and `--network host`, but the process-level exposure is minimised.

**Risks created**

- **R-110** — The data directory `/var/lib/islandr/` must be writable only by the `islandr` user. The sudo grant loads any `islandr-nft-*.nft` staged there, so another process able to write into that directory can inject arbitrary nftables rules. Mitigation: `chmod 700 /var/lib/islandr/`; only the `islandr` user owns the directory.
- **R-111** — The `wg set wg0 *` wildcard allows any `wg set` arguments for `wg0`. A malicious caller that already has a shell as `islandr` could inject a peer with a crafted public key or allowed-IPs. Mitigation: access as `islandr` already implies islandr is compromised — the blast radius is still bounded to WireGuard peer management on `wg0`.
- **R-112** — The Docker image cannot safely call `nft`/`wg` on the host without elevated container capabilities (`--cap-add NET_ADMIN`, `--network host`), which violate least-privilege. Mitigation: the demo Docker image uses mock adapters only (demo/dev). Production Docker support is targeted for 0.11.0 (v1 line) via a Unix socket proxy (ADR-0012).
- **R-113** — A distro update that changes the path of `nft` or `wg` (e.g. from `/usr/sbin/nft` to `/usr/bin/nft`) silently breaks the sudoers rule. Mitigation: deployment script uses `which nft` and `which wg` to verify paths match the sudoers file; CI smoke test calls `sudo -l -U islandr` and asserts the expected commands are listed.

**Accepted trade-offs**

- Slightly more complex initial setup than "just run as root". Offset by the deployment guide and the `setup-hub.sh` script in `docs/install/`.
- `sudo` adds one process fork per `nft`/`wg` call. At the call frequency islandr generates (reload on ACL change, not per-packet) this overhead is immeasurable.

## References

- [ADR-0003](0003-nftables-replaces-ufw.md) — nftables model and atomic reload pattern
- [ADR-0005](0005-hub-only-firewall.md) — firewall enforcement scope
- [docs/install/setup-hub.sh](../install/setup-hub.sh) — deployment script (sudoers block to be added)
- OWASP A05:2021 — Security Misconfiguration (running privileged services as root)
- `sudoers(5)` — man page for the sudoers file format and wildcard semantics

## Amendment (1.2.0, 2026-10-23): one fixed staging path

Ubuntu 26.04 replaces sudo with **sudo-rs**, whose `visudo` refuses a pattern in
a command argument. `setup-hub.sh` validates the file it writes, so on 26.04 it
aborted at the sudoers step: the native install did not work there at all.
Measured on the runner images (sudo 1.9.15 on 24.04, sudo-rs 0.2.13 on 26.04):

| | sudo 1.9.15 | sudo-rs 0.2.13 |
|---|---|---|
| `nft -f /var/lib/islandr/islandr-nft-*.nft` accepted by `visudo` | yes | **no** |
| that line at runtime, file written straight to disk | matches | **skipped**; the file's other lines and sudo itself keep working |
| exact path `nft -f /var/lib/islandr/islandr-nft-current.nft` | yes | yes |
| `wg set wg0 *` (bare trailing `*`) | yes | yes, matches any number of arguments |
| another file, `nft flush ruleset`, `nft list ruleset` | refused | refused |

The constraint above changes in one respect: `RealNftablesAdapter` now stages
every ruleset at **one fixed path**, `/var/lib/islandr/islandr-nft-current.nft`,
and serializes `validate` and `apply` so two calls never share it. Staging
deletes whatever is at the path first and then creates the file exclusively, so
a symlink there is replaced rather than written through — the per-call temp
file had that from its exclusive create.

The fixed name still matches the old pattern. That is deliberate:

- **Hubs updated in place** keep their sudoers untouched and keep working.
  `update.sh` never edits sudoers, and does not have to.
- **`setup-hub.sh`** checks which form the host's `visudo` accepts. It keeps the
  pattern where it can, so pinning a release before 1.2.0 still works, and writes
  the exact path where it cannot (sudo-rs).
- **A hub upgraded to 26.04 in place** keeps lines sudo-rs skips. Its last
  ruleset stays in the kernel, but no later change reaches it (R-199).
  `update.sh` warns where both conditions hold, the console error names the
  cause, and `docs/install.md` has the two-line fix.

The exact path is also the narrower grant: the `fnmatch(3)` traversal noted
above does not exist without a `*`. It is where the grant should end up on every
host; the pattern survives only for releases that predate the fixed name.

## Amendment (1.8.0, 2026-12-29): peer changes go through a checking helper

The grant `wg set wg0 *` allowed more than peer management. `wg set wg0 peer
<key> preshared-key <file>` makes `wg` read `<file>` as root, and `wg show wg0
dump`, also granted, prints the key it read. A process running as `islandr`
could so read any file that holds a WireGuard key, whoever it belongs to
(R-203). Measured on Ubuntu 22.04 (sudo 1.9.9) and 26.04 (sudo-rs 0.2.13).

| Criterion | Helper owned by root (chosen) | Narrower sudoers pattern | Socket proxy for native hubs too ([ADR-0012](0012-docker-socket-proxy.md)) |
|---|---|---|---|
| Closes the hole | +1 | −1 *(a `*` matches spaces: whatever follows an allowed path is allowed too; sudo-rs refuses such patterns anyway)* | +1 |
| Effort, and parts to operate | 0 *(one script)* | +1 | −1 *(a second service on every hub)* |
| Existing hubs keep working after an update | +1 *(helper absent: `wg` is called as before)* | 0 | 0 |

`setup-hub.sh` installs [`/usr/local/libexec/islandr-wg`](../install/islandr-wg)
and grants `islandr-wg set wg0 *` instead. The helper accepts exactly one peer
per call, with `remove`, `allowed-ips` or `preshared-key`, and checks the form of
every value.

- **The preshared key arrives on standard input, never as a path.** Islandr owns
  the directory its key files used to live in, so a path there can be a symlink,
  or be swapped between the check and the read. The helper reads the key itself,
  checks it and passes it to `wg` through its own pipe. That pipe belongs to
  root, so `wg` can open it without `dac_override`, which the AppArmor profile of
  Ubuntu 26.04 withholds ([ADR-0034](0034-preshared-key-files-under-etc-wireguard.md)).
  With the helper, no preshared key touches the disk.
- **Hubs set up before 1.8.0 change nothing by updating.** Islandr looks for the
  helper once, at startup. Where it is missing, it calls `wg` as before.
  `update.sh` points to the manual switch in `docs/install.md`, "Narrowing the
  wg grant".
- **R-111 remains, smaller:** a caller running as `islandr` can still add, change
  and remove peers on `wg0`. It can no longer set anything else on the interface.
- **R-205 is new:** the helper is one more file that has to match. Without it, or
  without its sudoers line, peer changes stop.
