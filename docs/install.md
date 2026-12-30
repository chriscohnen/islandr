# Installing Islandr

Two deployment paths:

| Path | Best for |
|---|---|
| [Native binary + systemd](#native-binary--systemd) | Production — runs as an unprivileged user with scoped `sudo` for `nft` and `wg` ([ADR-0011](adr/0011-process-privilege-model.md)) |
| [Docker Compose](#docker-compose) | Evaluate from a bare `docker run`; **enforce in production** by attaching the host socket proxy ([ADR-0012](adr/0012-docker-socket-proxy.md)) |

> **Docker in production** is available in 0.11.0 (v1 line): a Unix socket proxy on the host performs the privileged `wg`/`nft` work while the container stays unprivileged ([ADR-0012](adr/0012-docker-socket-proxy.md)). See [Enforce in production](#5-enforce-in-production-unix-socket-proxy).

Both paths require a **Linux host (Ubuntu 22.04+ or Debian 12+)** with:
- WireGuard kernel module loaded (`modprobe wireguard`)
- `nftables` installed and the `nft` CLI available
- A configured `wg0` interface (a keypair + `[Interface]` section — Islandr manages peers, not the interface itself)
- **256 MB RAM, and that is a floor rather than a comfortable figure.** The unit caps the heap at 96 MB (`-Xmx96m` in `ExecStart`, override with `ISLANDR_MAX_HEAP`). Measured on a 1 GB VPS with that cap: 236 MB resident during a discovery scan against a real subnet, 252.8 MB peak — so 256 MB leaves almost nothing spare, and 512 MB is the size at which you stop thinking about it. Without the cap a native image takes up to 80% of the host's RAM as its maximum heap and grows into it, which makes the figure follow the host rather than the service. Below roughly 192 MB the kernel OOM killer terminates it mid-startup: the service shows `code=killed, signal=KILL`, `journalctl -u islandr` carries no stack trace, and only `dmesg`/`journalctl -k` names the cause. A 1 GB swap file is enough on a small VPS.
- **Ports 80 and 443 free.** Islandr terminates TLS itself ([ADR-0015](adr/0015-builtin-tls-termination.md)) and needs port 80 for the ACME HTTP-01 challenge, which RFC 8555 always validates on port 80 — not configurable on either side. On a host that already runs nginx/apache/caddy, bind Islandr to loopback ports instead and put that proxy in front ([reverse-proxy.md](install/reverse-proxy.md)).

macOS and Windows are dev-only. Without `ISLANDR_WG_MODE=real` the binary defaults to a mock adapter — no real tunnel is configured.

---

## Native binary + systemd

Three commands on a fresh Debian or Ubuntu VPS:

```bash
curl -fsSL https://raw.githubusercontent.com/chriscohnen/islandr/main/docs/install/setup-hub.sh -o setup-hub.sh
less setup-hub.sh          # read before you run it as root
sudo bash setup-hub.sh
```

[`install/setup-hub.sh`](install/setup-hub.sh) checks the prerequisites,
downloads and verifies the binary, creates the system user, writes the sudoers
entry, the env file and the unit, starts the service, and prints the installed
paths plus the start, stop and journal commands at the end.

### Options

```bash
# Interface other than wg0, or a pinned version:
sudo WG_INTERFACE=wg1 ISLANDR_VERSION=v0.20.0 bash setup-hub.sh
# Ports 80/443 already taken by a proxy — bind to loopback instead:
sudo ISLANDR_HTTP_HOST=127.0.0.1 ISLANDR_HTTP_PORT=8080 ISLANDR_HTTPS_PORT=8443 bash setup-hub.sh
# Admin Console reachable over the WireGuard tunnel only:
sudo ISLANDR_HTTP_HOST=10.0.0.1 bash setup-hub.sh    # the hub's wg0 address
```

`ISLANDR_HTTP_HOST` decides who can reach the console. `0.0.0.0` is every
interface including the public one and is what the built-in TLS/ACME setup
needs; the WireGuard address restricts it to tunnel clients; `127.0.0.1` means
this host only, which is right when a reverse proxy sits in front and wrong
otherwise — a local `curl` will still succeed and hide the mistake.

### The same thing by hand

Every step the script performs is written out in
[install/manual.md](install/manual.md) — system user, sudoers entry, env file,
unit file, the fail-closed boot ruleset, TLS, and encrypted key retention. That
page is the reference; this one is the path.

---

## Installing on a hub that already runs WireGuard

Islandr never writes `/etc/wireguard/<iface>.conf`. It configures peers at
runtime with `wg set`, and the service is not privileged to touch that file
anyway — its sudo covers `nft` and `wg` ([ADR-0011](adr/0011-process-privilege-model.md),
[ADR-0030](adr/0030-wireguard-config-file-ownership.md)). Installing it on a
working hub therefore changes nothing about how that hub runs, and the order
below keeps it that way.

One thing the installer does add under `/etc/wireguard`: its own directory
`/etc/wireguard/islandr` (owned by `islandr`, group `root`, mode 2750), and
execute-only access on `/etc/wireguard` for the group `islandr` so the service
can reach it. That group may pass through, not list; your config and keys keep
their own modes.
The directory holds a preshared key for the moment one `wg` call needs it,
because on Ubuntu 26.04 that is the only place `wg` may read one from
([ADR-0034](adr/0034-preshared-key-files-under-etc-wireguard.md)).

This order is for the native install. Behind the
[host proxy](#5-enforce-in-production-unix-socket-proxy) a container enforces
from its first start.

1. **Install.** Firewall writes are paused on a fresh database, so no nftables
   table is applied and no peer is touched. Existing peers keep working.
2. **Import your peers** — Peers → *Import from wg0*. Until a peer is imported,
   Islandr does not know it: it has no ACL grants, and it is not covered by
   Islandr's address allocation.
3. **Activate enforcement** — Settings → Firewall, clear *Pause firewall
   writes*. This is the step that matters: the generated `forward` chain is
   `policy drop` with accept rules only for peers Islandr knows, so anything
   still unimported loses forwarding at that moment. The Admin Console asks
   before saving if it finds such peers.

Two properties worth knowing once it runs:

- Peers Islandr manages are kernel state. A reboot or a
  `systemctl restart wg-quick@<iface>` brings the interface back with only the
  peers in your file; Islandr re-applies its own at startup and repairs the same
  drift within one activity-poller tick while it is running.
- Peers in your file that were never imported keep reaching the hub itself —
  Islandr's ruleset filters forwarded traffic, not traffic to the hub. The
  Dashboard reports how many there are.

To leave again: **Peers → Export to wg0.conf**, append the downloaded `[Peer]`
blocks to your server config, then remove the service. The export carries no
`[Interface]` section.

---

## Docker Compose

> A **bare** `docker run` / compose (below) boots the full GUI so you can evaluate islandr and build a complete configuration — but the container is unprivileged, so enforcement runs in a degraded *"enforcement unavailable"* state (changes are saved, not applied). To **enforce in production**, attach the host socket proxy in [step 5](#5-enforce-in-production-unix-socket-proxy) ([ADR-0012](adr/0012-docker-socket-proxy.md)). The [native binary + systemd](#native-binary--systemd) path remains the other production option.

### 1. Prerequisites

```bash
# Install Docker
curl -fsSL https://get.docker.com | sh
```

### 2. Create docker-compose.yml

```yaml
services:
  islandr:
    image: ghcr.io/chriscohnen/islandr:latest
    ports:
      - "8080:8080"
    environment:
      ISLANDR_ADMIN_USER: admin
      ISLANDR_ADMIN_PASSWORD: "${ISLANDR_ADMIN_PASSWORD}"
      ISLANDR_ENCRYPTION_KEY: "${ISLANDR_ENCRYPTION_KEY}"
      QUARKUS_HTTP_HOST: 0.0.0.0
      QUARKUS_HTTP_PORT: "8080"
    restart: unless-stopped
```

Put the password and the private-key-retention encryption key (ADR-0007) in a `.env` file next to
`docker-compose.yml` (never commit it). Generating the encryption key now means `encrypted`
retention is selectable in Settings from the first start, instead of an extra step later:

```bash
{
  echo "ISLANDR_ADMIN_PASSWORD=$(openssl rand -base64 24)"
  echo "ISLANDR_ENCRYPTION_KEY=$(openssl rand -base64 32)"
} > .env
chmod 0600 .env
cat .env   # save the admin password
```

### 3. Start

```bash
docker compose up -d
docker compose logs -f
```

### 4. Verify

```bash
# Open the admin console
curl http://localhost:8080
```

### 5. Enforce in production (Unix socket proxy)

The image above **boots and runs the full GUI**, but a container is unprivileged and cannot touch the host's WireGuard or nftables — so out of the box it runs in a degraded *"enforcement unavailable"* state: changes are saved but not applied. To enforce, add the **host-side socket proxy** ([ADR-0012](adr/0012-docker-socket-proxy.md)): a tiny systemd service that performs the privileged `wg`/`nft` operations while the container stays unprivileged and only talks to its socket.

> **Snap Docker is not compatible with this step.** If Docker was installed via `snap install docker` (common on Ubuntu, e.g. if it was already on the host for other containers before islandr), `dockerd` runs in a confined mount namespace that can only bind-mount paths under `$HOME`, `/mnt`, or `/media` — it cannot create or mount `/var/lib/islandr` or `/run/islandr/proxy.sock`, failing with `mkdir ...: read-only file system` even if that path already exists on the real host. This is independent of file permissions and isn't fixable from the compose side. Either install Docker via the official method above instead (the clean fix), or, if migrating an existing snap-Docker host with other containers isn't practical, relocate both shared paths under `$HOME`:
>
> - Point `/var/lib/islandr` at a real directory under `$HOME` in compose, then make `/var/lib/islandr` on the host a symlink to it (the proxy binary hardcodes that path, so it's a "make the path resolve there" workaround, not a config option).
> - Change `ListenStream=` in `/etc/systemd/system/islandr-proxy.socket` to a path under `$HOME` (this one *is* freely configurable — the proxy just takes whatever fd systemd hands it), and mount that real path to `/run/islandr/proxy.sock` in compose.
> - `islandr-proxy.service` hardens with `ProtectHome=read-only` (not `true`) specifically so these symlinked/relocated paths under `$HOME` stay readable — see [#36](https://github.com/chriscohnen/islandr/issues/36) if you're on an older install with `ProtectHome=true`.

**a. Install the socket proxy on the host** (needs `wg` and `nft` present):

```bash
curl -fsSL https://github.com/chriscohnen/islandr/releases/latest/download/install-proxy.sh | sudo bash
```

It installs the `islandr-proxy` binary (checksum-verified), a socket-activated systemd unit listening on `/run/islandr/proxy.sock` (owned `islandr:islandr`, mode `0600`), and scoped sudoers rules. Pin a version with `ISLANDR_PROXY_VERSION=v0.11.0`, or download and read it first before piping to `sudo bash`.

**b. Mount the socket and the shared state dir into the container.** Extend the compose:

```yaml
services:
  islandr:
    image: ghcr.io/chriscohnen/islandr:latest
    ports:
      - "8080:8080"
    environment:
      ISLANDR_ADMIN_USER: admin
      ISLANDR_ADMIN_PASSWORD: "${ISLANDR_ADMIN_PASSWORD}"
      QUARKUS_HTTP_HOST: 0.0.0.0
      # A container already defaults to socket mode; set it explicitly to be clear:
      ISLANDR_WG_MODE: socket
      ISLANDR_NFT_MODE: socket
    volumes:
      - /run/islandr/proxy.sock:/run/islandr/proxy.sock   # the privileged host helper
      - /var/lib/islandr:/var/lib/islandr                 # shared ruleset + SQLite DB
    restart: unless-stopped
```

The `/var/lib/islandr` bind mount is shared with the proxy: islandr writes the validated ruleset there and the proxy applies it (`nft -f /var/lib/islandr/ruleset.nft`). The managed WireGuard interface defaults to `wg0` — if you use another name, set `ISLANDR_WG_INTERFACE` on **both** the container and the `install-proxy.sh` step.

If you're extending an evaluation setup from [step 2](#2-create-dockercomposeyml) that had no explicit `volumes:` entry, your existing config lives in an **anonymous** volume (from the image's `VOLUME /var/lib/islandr`), not at this new bind-mount path — switching to the bind mount above starts the container against an empty `/var/lib/islandr` unless you back it up first.

Easiest: in the Admin Console, **Settings → Config export/import**, export a JSON snapshot before switching, then import it once the container is back up on the new mount. Tick **Include secrets** for a snapshot you mean to restore: without it the file carries no private keys, passwords, client secrets, API keys or webhooks, so a restore from it leaves those empty, and the file is safer to hand to someone else. Pre-shared keys have their own box, ticked by default: without them every device keeps a configuration the restored hub no longer answers. Alternatively, copy the raw volume contents across (also captures the SQLite DB itself, not just the config):

```bash
docker inspect <container> --format '{{ range .Mounts }}{{ .Name }} -> {{ .Destination }}{{ "\n" }}{{ end }}'
docker run --rm -v <volume-name-from-above>:/from -v /var/lib/islandr:/to alpine sh -c "cp -a /from/. /to/"
```

The generated `inet islandr` table hooks the host's `forward` chain, but only to police traffic actually entering or leaving via the WireGuard interface — anything else is accepted immediately and left to the rest of the host/other tables. So enforcement is safe to enable on a host that also runs other containers or services; it does not lock down forwarding for traffic unrelated to WireGuard.

**Attaching the proxy starts enforcement at once.** There is no paused state as on a native install, and the settings do not offer one. On a host whose WireGuard interface already carries peers, those that Islandr does not know stay connected but lose forwarding until you have imported them (Peers → *Import from wg0*) and given them access. Reading the interface needs the proxy too, so this cannot be done beforehand; pick a quiet moment.

**c. Verify.** In the admin console, **Settings → Enforcement** shows *Socket proxy — active* and the "enforcement unavailable" banner is gone. Any configuration built while degraded is reconciled and applied automatically once the proxy connects.

**Troubleshooting: recovering from a bad ruleset.** The `inet islandr` nftables table is applied fresh from the database on every container start (`ruleCount=0` in the logs means no ACL grants exist yet — the table still gets installed with its default-drop policy). If islandr itself, or something else on the host, becomes unreachable after enabling enforcement, you can remove the table immediately without touching the container:

```bash
sudo nft delete table inet islandr
```

This just hands `forward` traffic back to whatever else is on the host; islandr reapplies the table on its next restart (or the next ACL change), so treat this as a way to get back in, not a permanent fix. If the problem was islandr itself being unreachable on its own port, check `docker ps` / `docker inspect <container> --format '{{json .NetworkSettings.Ports}}'` for the actual published ports first — an empty `{}` there means a port-mapping/container problem, not a firewall one, and deleting the table won't help.

---

## Reaching a partner through the hub's address

Some partner systems admit only fixed source addresses. Create a site of kind
**External network** with the partner's public range as its CIDR (for example
`203.0.113.0/28`), add the partner's systems as resources and grant them as
usual. Islandr then

- routes exactly that range into the tunnel on every device of the central hub
  (split tunnel: added to `AllowedIPs`; full tunnel already routes everything),
- sends it on through the hub's WAN interface with the hub's public address
  (`masquerade` in the nat chain of `inet islandr`, only tunnel subnet →
  that range),
- never scans the range in discovery.

A partner with several separate addresses is one external site with several ranges:
enter the first as the CIDR and add the others under **Add address range**. Every range
is routed, masqueraded and covered by grants alike. Devices that are already set up
route a new range only after their configuration is imported again. A site holds up
to 16 ranges, they must not overlap, and only external networks can have more than one.

Islandr clamps the TCP segment size of every connection that crosses the WireGuard
interface to what the tunnel carries (the interface's MTU minus the headers; the
rules `islandr:mss-clamp` sit at the top of the forward chain). A hub whose
`wg0.conf` used to carry `iptables -t mangle ... -j TCPMSS --clamp-mss-to-pmtu`
or `nft ... maxseg size set` lines in `PostUp` and `PreDown` can drop them; keeping
them does no harm, both sides set the same value. Editing `wg0.conf` changes nothing
in the running kernel: rules that `wg-quick` already added stay until the next reboot
or until you delete them by hand (`iptables -t mangle -D …` with the same arguments
as the line you removed). Do not restart `wg-quick@wg0` for this; it drops every tunnel. If Docker, ufw or another firewall
also drops forwarded packets, it needs its own allow rule for the partner range;
Islandr's `accept` is not the last word.

Islandr also looks at the hub's other firewalls. After each successful apply it
reads the kernel ruleset (read-only) and, if another base chain on the forward
hook has `policy drop` (ufw, Docker, iptables-nft), the **Firewall** page says so,
with a ready-to-run command per partner range when ufw is present, for example
`ufw route allow in on wg0 out on eth0 to 203.0.113.0/28`. Islandr never writes
to those firewalls. In the Docker/socket-proxy setup no change is needed once the
proxy is updated. On a native install add one line to `/etc/sudoers.d/islandr`
(`visudo -c` afterwards); without it the page shows that the check could not run.
The same line lets Islandr notice, once a minute, when somebody changes its own
rules by hand. Press **Resync** on the Firewall page once after adding it:

```bash
echo "islandr ALL=(root) NOPASSWD: $(command -v nft) -j list ruleset" | sudo tee -a /etc/sudoers.d/islandr
sudo visudo -c
```

Use this one-liner, not the `cat > /etc/sudoers.d/islandr <<SUDOERS` block from
`setup-hub.sh`. That block relies on variables the script sets (`$NFT_BIN`,
`$WG_BIN`, `$NFT_STAGED`); pasted into a shell they expand to nothing and
overwrite the file with rules that name no command, so Islandr can no longer
reload the firewall. If that happened, rewrite the file with the absolute paths
(`command -v nft`, `command -v wg`) and run `sudo visudo -cf /etc/sudoers.d/islandr`
until it says `parsed OK`.

A partner behind a content delivery network is a poor fit for fixed ranges: its
addresses change, and a browser may resolve the name to an address you did not
enter, which then bypasses the tunnel. Enter the exact addresses the partner
publishes, and check an address with `curl --resolve <name>:443:<address> https://<name>/`.

Give the partner the hub's public address to admit. Forwarding must be on, as
for any site (`net.ipv4.ip_forward=1`, and `net.ipv6.conf.all.forwarding=1`
for an IPv6 range). The WAN interface comes from the default route; if the hub
has several uplinks, set it under **Settings → Network → Egress for external
networks**. Without a known interface nothing is translated and the hub logs a
warning.

Who used it is in the hub's kernel log: every grant that reaches an external
site logs a new connection once a minute, prefixed with the device's name.

```bash
sudo journalctl -k --grep islandr-egress
```

An external site cannot have a site peer or an edge hub: the traffic leaves at
the central hub. If the fixed address has to be a different one, run a small
hub there and connect it as a site peer instead — the partner's range is then
an ordinary internal site behind that peer.

Backups of the configuration to an S3 bucket, with a key you write down, are described in [install/backup-s3.md](install/backup-s3.md).

## Certificate over DNS-01, with a token that cannot touch your domain

With DNS-01, Let's Encrypt looks for a TXT record at `_acme-challenge.<your hub>`,
and Islandr can write it through Cloudflare's API. The token for that needs
`Zone:DNS:Edit`, and Cloudflare grants this per zone, not per record: whoever
gets hold of the token can redirect every name in the zone, mail included. The
token is encrypted in Islandr's database when `ISLANDR_ENCRYPTION_KEY` is set,
but the running service has to be able to read it.

Let's Encrypt follows a CNAME at that name. So the record can live in a zone
that holds nothing else, and the token only needs that one:

1. Add a second zone at Cloudflare that you use for nothing else, for example a
   spare domain. The DNS of your main domain can stay where it is, with any provider.
2. In the DNS of your main domain, add this entry once. Leave it there; every
   renewal needs it:

   ```
   _acme-challenge.vpn.example.com.  CNAME  vpn.acme.example.net.
   ```

3. Create an API token with `Zone:DNS:Edit` for the second zone only.
4. In Settings → TLS → Let's Encrypt, choose DNS-01 and Cloudflare, enter the
   target of the CNAME (`vpn.acme.example.net`) under *Name for the check
   record*, and paste the token.

If the name stays empty, Islandr writes `_acme-challenge.<your hub>` into the zone of
your domain, as before. To move an existing hub over, fill in the same form
again with the domain, the name and the new token, then delete the old token at
Cloudflare. If something is wrong with the new entries, the current certificate
stays in place and the page shows the error.

## Post-install checklist (native binary / production)

- [ ] Reverse proxy with TLS in front of port 8080
- [ ] Admin password saved securely, not committed to version control
- [ ] `wg0` interface up and WireGuard server keys configured in Islandr Settings
- [ ] OIDC provider configured (Settings → Identity) — local admin is for recovery only.
      For Microsoft 365 / Entra ID see [install/identity-microsoft365.md](install/identity-microsoft365.md)
- [ ] Firewall dry-run **disabled** once the generated ruleset looks correct (Settings → Firewall)
- [ ] Backup job for `/var/lib/islandr/data/islandr.db` — contains OIDC client secrets, treat
      accordingly (`scripts/backup.sh`, see below)
- [ ] `sudo journalctl -u islandr` shows no errors on first start

---

## Security keys, and getting back in without one

The local recovery admin can register security keys (WebAuthn / passkeys). Two
things about that are worth knowing before you enrol one.

**A credential is bound to a name, and an IP address is not one.** A console
reached at `https://10.77.140.1` cannot use security keys at all — not for want
of a feature, but because the standard has nothing to bind the credential to.
That is what the resolver's `hub.<zone>` record and the self-signed certificate
exist for; with a real domain in front, the domain works just as well.

**If every key is lost, the way back in is on the hub, not in the browser.**

```bash
sudo sed -i 's/^#\?ISLANDR_WEBAUTHN_RESET=.*/ISLANDR_WEBAUTHN_RESET=true/' /etc/default/islandr \
  || echo 'ISLANDR_WEBAUTHN_RESET=true' | sudo tee -a /etc/default/islandr
sudo systemctl restart islandr
```

The service starts normally and removes every key registered for the recovery
admin; the password login is untouched and still works. The removal is written
to the audit log — whoever runs a reset is not necessarily whoever notices it
happened.

**Then take the variable out again.** While it stays set, *every* restart
clears the keys registered since — including one enrolled a minute ago. Islandr
warns about this in the log on every boot while it is set, but the log is not
where you will be looking.

```bash
sudo sed -i '/^ISLANDR_WEBAUTHN_RESET=/d' /etc/default/islandr
sudo systemctl restart islandr
```

Setting it needs shell access on the hub, which already implies the database
and this file — so it is not a new way in, only a documented way back
([ADR-0028](adr/0028-webauthn-library-and-integration.md)).

## Backups

`scripts/backup.sh` writes a consistent, gzip-compressed, rotated backup of the SQLite database —
via `sqlite3 .backup`, not a raw file copy, so a backup taken while the service is running can't
end up torn or corrupt:

```bash
sudo bash scripts/backup.sh                 # → /var/backups/islandr, 14-day local retention
sudo bash scripts/backup.sh /mnt/backups     # custom destination
```

Add it to cron for a daily run:

```
0 3 * * * root DB_PATH=/var/lib/islandr/data/islandr.db /opt/islandr/backup.sh
```

The database contains OIDC client secrets as they are. Stored device keys and the Entra certificate's
key are encrypted if `ISLANDR_ENCRYPTION_KEY` is set (step 5 above), and a copy restored on another
server needs that same key to read them. Backups inherit that sensitivity: written `0600`, owned by
the DB file's owner. The script only handles local rotation — for off-host retention, `rsync`/`scp` the `.gz`
output elsewhere, or point `restic backup` at the destination directory instead.

---

## Adopting the fail-closed boot ruleset

Skip this if `systemctl status islandr-boot-firewall.service` finds the
service. If it does not, this hub was set up before 0.22.0, and no update adds
the ruleset — `update.sh` swaps the binary and deliberately touches nothing
under `/etc/systemd`. It reports the gap after an update rather than fixing it,
because changing a unit file behind an administrator's back is the thing the
1.0 upgrade promise exists to avoid.

What is missing: Islandr's nftables table is built from the database and
applied at startup, and it does not survive a reboot. If the tunnel comes up
first — or if Islandr fails to start at all — forwarding runs with the kernel's
own `accept` policy and the peers written in the interface config. The VPN
works and access control is not running ([ADR-0031](adr/0031-fail-closed-boot-ruleset.md),
[#84](https://github.com/chriscohnen/islandr/issues/84)).

Do not re-run `setup-hub.sh` for this — it is not idempotent and expects an
untouched host. Add the three pieces instead. First the two sudoers lines that
let Islandr hand over; `visudo -c` before you rely on them, a broken sudoers
file locks you out of `sudo` entirely:

```bash
NFT=$(command -v nft)
sudo tee -a /etc/sudoers.d/islandr >/dev/null <<EOF
islandr ALL=(root) NOPASSWD: $NFT list table inet islandr-boot
islandr ALL=(root) NOPASSWD: $NFT delete table inet islandr-boot
EOF
sudo visudo -c
```

Then the ruleset and its unit (replace `wg0` if your interface is named
differently):

```bash
NFT=$(command -v nft)
sudo install -d -m 0755 /etc/islandr
sudo tee /etc/islandr/boot.nft >/dev/null <<'EOF'
table inet islandr-boot {
    chain forward {
        type filter hook forward priority 0; policy accept;
        iifname "wg0" drop
        oifname "wg0" drop
    }
}
EOF
sudo chmod 0644 /etc/islandr/boot.nft
sudo tee /etc/systemd/system/islandr-boot-firewall.service >/dev/null <<EOF
[Unit]
Description=Islandr — fail-closed boot ruleset (removed once Islandr is enforcing)
DefaultDependencies=no
After=nftables.service
Before=wg-quick@wg0.service network-pre.target
Wants=network-pre.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$NFT -f /etc/islandr/boot.nft
ExecStop=-$NFT delete table inet islandr-boot

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable islandr-boot-firewall.service
```

**Enable it, do not start it.** Starting the service on a running hub applies
the drop table immediately and forwarding stops until Islandr removes it, which
only happens when Islandr next starts. To exercise the handover now rather than
at the next reboot, do both in one go and accept a few seconds of interruption:

```bash
sudo systemctl start islandr-boot-firewall && sudo systemctl restart islandr
sudo nft list tables          # expect: inet islandr — and no inet islandr-boot
```

A hub of this age is usually missing the unit's boot ordering too. If
`/etc/systemd/system/islandr.service` has no `Before=wg-quick@<iface>.service`,
add that and the restart limits from the current template — the unit written by
[`setup-hub.sh`](install/setup-hub.sh) is the reference.

---

## sudo-rs on Ubuntu 26.04

**Do this before anything else if `update.sh` printed a warning about it**: until
then, no grant or revocation you make reaches the firewall.

Ubuntu 26.04 replaces `sudo` with sudo-rs, which ignores a sudoers line that has
a pattern in a command argument. Every hub set up before 1.2.0 grants `nft` its
staging file that way — `islandr-nft-*.nft` — so on a hub upgraded to 26.04 in
place, Islandr can no longer apply a firewall change. The ruleset already in the
kernel stays; nothing after it arrives. sudo itself, and Islandr's `wg` lines,
keep working, which is why this is easy to miss. The console reports it as an
nftables error that names the sudoers file.

Since 1.2.0 Islandr stages its ruleset at one fixed path, so the grant can name
it exactly. Update to 1.2.0 or later first, then:

```bash
sudo cp /etc/sudoers.d/islandr /root/sudoers.islandr.bak
sudo sed -i 's#islandr-nft-\*\.nft#islandr-nft-current.nft#' /etc/sudoers.d/islandr
sudo visudo -c -f /etc/sudoers.d/islandr     # must say: parsed OK
sudo systemctl restart islandr
```

The two `nft -c -f` / `nft -f` lines now end in
`/var/lib/islandr/islandr-nft-current.nft`. Nothing else in the file changes.
This exact form also works on hosts with classic `sudo`, and it is the narrower
grant, so there is no reason to keep the pattern on any host running 1.2.0 or
later ([ADR-0011](adr/0011-process-privilege-model.md), amendment for 1.2.0).

## Preshared keys on Ubuntu 26.04

Skip this if your hub was set up with 1.2.0 or later, or if `update.sh` did not
mention it. Peers without a preshared key are not affected either way.

`wg` never takes a preshared key as an argument — the process list is readable
by every account on the host — so it reads it from a file. Ubuntu 26.04 ships
an AppArmor profile for `wg` that allows reading files only under
`/etc/wireguard`, and that denies `wg` the right to override file permissions,
so running it as root does not help. The only symptom is `fopen: Permission
denied` when a peer with a preshared key is created
([ADR-0034](adr/0034-preshared-key-files-under-etc-wireguard.md)).

Since 1.2.0 Islandr writes that file to `/etc/wireguard/islandr`. A hub set up
earlier lacks the directory and, for the native install, the line in the unit
that lets the service write there. `update.sh` touches nothing under `/etc`, so
add both by hand:

```bash
# The directory, and passage through /etc/wireguard for the islandr group only.
sudo install -d -m 0700 -o root -g root /etc/wireguard   # no-op if it exists
sudo chgrp islandr /etc/wireguard
sudo chmod g+x,g-rw /etc/wireguard
sudo install -d -m 2750 -o islandr -g root /etc/wireguard/islandr   # setgid root, see below

# Let the service write there (ProtectSystem keeps /etc read-only otherwise).
UNIT=islandr          # Docker with the socket proxy: UNIT=islandr-proxy
sudo mkdir -p "/etc/systemd/system/$UNIT.service.d"
printf '[Service]\nReadWritePaths=-/etc/wireguard/islandr\n' \
  | sudo tee "/etc/systemd/system/$UNIT.service.d/preshared-keys.conf"
sudo systemctl daemon-reload
sudo systemctl restart "$UNIT"
```

The directory is setgid `root` on purpose. The AppArmor profile also takes away
`wg`'s right to override file permissions, so root's `wg` reads a key file only
if the ordinary bits let it. Islandr writes each file 0640; the setgid bit puts
it in group `root`, and that group read is the way in. A plain 0700 directory
owned by `islandr` would be closed to root's `wg` — measured, not assumed.

If `/etc/wireguard` belongs to a group other than `root` on your host, leave
the `chgrp` out and grant the `islandr` user passage another way, for example
`sudo setfacl -m u:islandr:x /etc/wireguard`.

The drop-in adds to your unit instead of editing it, and the `-` in front of the
path keeps the service starting even if the directory is removed later.
Islandr then falls back to its old location, which works on every host without
that AppArmor profile.

## Narrowing the wg grant

Optional, for a native hub set up before 1.8.0. Everything keeps working
without it.

Such a hub has the line `wg set <interface> *` in `/etc/sudoers.d/islandr`. The
`*` allows more than Islandr needs: `wg` can also be told to read a preshared
key from any file, and it reads that file as root. Someone who had already taken
over the Islandr process could use this to read a WireGuard key that only root
may read. Since 1.8.0 a small helper, `/usr/local/libexec/islandr-wg`, checks
every argument first, and sudo allows only the helper
([ADR-0011](adr/0011-process-privilege-model.md), amendment for 1.8.0).

`update.sh` touches nothing under `/etc`, so make the switch by hand. Update to
1.8.0 or later first, then:

```bash
sudo install -d -m 0755 /usr/local/libexec
curl -fsSL https://github.com/chriscohnen/islandr/releases/latest/download/islandr-wg -o islandr-wg
less islandr-wg          # read before you let it run as root
sudo install -m 0755 -o root -g root islandr-wg /usr/local/libexec/islandr-wg

sudo cp /etc/sudoers.d/islandr /root/sudoers.islandr.bak
sudo sed -i -E 's#NOPASSWD: *[^ ]*/wg set #NOPASSWD: /usr/local/libexec/islandr-wg set #' /etc/sudoers.d/islandr
sudo visudo -c -f /etc/sudoers.d/islandr     # must say: parsed OK
sudo systemctl restart islandr
```

The journal then says `peer changes through /usr/local/libexec/islandr-wg`.
Islandr decides this at startup and uses the helper as soon as the file is
there, so do not leave the file without the sudoers line: sudo would refuse
every peer change, and the console would say so.

**Going back to a version before 1.8.0** needs the old line again, because those
versions call `wg` themselves. `update.sh` prints a warning in that case:

```bash
sudo sed -i -E "s#NOPASSWD: *[^ ]*/islandr-wg set #NOPASSWD: $(command -v wg) set #" /etc/sudoers.d/islandr
sudo rm /usr/local/libexec/islandr-wg
sudo visudo -c -f /etc/sudoers.d/islandr     # must say: parsed OK
sudo systemctl restart islandr
```

## Adding an encryption key to a hub that has none

`setup-hub.sh` and the Compose example set `ISLANDR_ENCRYPTION_KEY` from the start. On a hub without
one, the backup page says so. Without it, the access to your backup bucket, the backup key, the TLS
key and similar secrets are readable in the database, so anyone with a copy of that file has them.

On a native hub:

```bash
sudo grep -q '^ISLANDR_ENCRYPTION_KEY=.' /etc/default/islandr || \
  echo "ISLANDR_ENCRYPTION_KEY=$(openssl rand -base64 32)" | sudo tee -a /etc/default/islandr >/dev/null
sudo systemctl restart islandr
sudo journalctl -u islandr --since "2 min ago" | grep -i encrypt
```

In a container install, add the line to `.env` and run `docker compose up -d`.

At that start Islandr also encrypts what is already stored, and the log says how many values it was.
Device keys are included if private key retention is set to `encrypted`; with `plaintext`, change the
setting. Client secrets of identity providers and webhook secrets stay readable, with or without a key.

**Keep a copy of the key away from the hub**, next to the backup key. Without it the encrypted values
cannot be read again, and would have to be entered anew.

---

## Upgrading

**Native binary:** [`scripts/update.sh`](../scripts/update.sh) downloads the target release (latest
by default, or a specific version/RC), verifies its checksum, stops the service, swaps the binary,
and restarts it. It assumes the standard layout from this page — binary at `/opt/islandr/islandr`,
service `islandr.service`, database at `/var/lib/islandr/data/islandr.db` — which is also what
[`setup-hub.sh`](install/setup-hub.sh) creates.

```bash
curl -fsSL https://raw.githubusercontent.com/chriscohnen/islandr/main/scripts/update.sh -o update.sh
sudo bash update.sh                 # latest stable release
sudo bash update.sh --pre           # latest release, candidates included
sudo bash update.sh v0.16.0         # pin a specific version
sudo bash update.sh --rollback      # undo the last update
```

With no argument it takes whatever GitHub's `/releases/latest` returns — the newest release that is
neither a draft nor a prerelease, the same one the Admin Console's version check compares against.
You do not need to know the version number. Release candidates are only installed when you ask for
them, by `--pre` or by naming the tag.

Fetch it again every time, as the first line above does. **`update.sh` updates
the binary, never itself** — a copy kept in your home directory stays whatever
it was the day you downloaded it, including the checks it does not yet have.
Each release also carries it as an asset, if you would rather pin the script to
the version it installs.

Read it before piping straight to `sudo bash` if you'd rather not fetch-and-run blind.

Before swapping the binary it copies the current one to `/opt/islandr/islandr.prev` and takes a
hot `sqlite3 .backup` of the database to `islandr.db.prev`. It then watches the new version for
15 seconds — longer than the unit's `RestartSec`, so a process that starts and immediately dies is
not mistaken for a healthy one — and restores both backups if it does not stay up. The database is
part of that on purpose: Islandr runs its 70-odd Flyway migrations at startup and ships no undo
migrations, so a version that migrates and *then* fails leaves behind a schema the previous binary
refuses to validate — putting only the binary back would not start either. The service is already
stopped when the copy is taken, so `sqlite3` is preferred (its `.backup` folds any write-ahead log
into one file) but not required; without it a plain file copy is equally safe.

A crash-looping service counts as "was running" — `systemctl is-active` reports `activating` for
one, which the script would otherwise read as "was stopped, leave it stopped", exactly in the case
where an update is meant to fix it.

<details>
<summary>Or by hand</summary>

```bash
# 1. Download the new binary
ARCH=$(dpkg --print-architecture)
cd /tmp
BASE="https://github.com/chriscohnen/islandr/releases/latest/download"
curl -fL -O "$BASE/islandr-runner-linux-${ARCH}"
curl -fL -O "$BASE/islandr-runner-linux-${ARCH}.sha256"

# 2. Verify checksum — this must print "OK"
sha256sum -c "islandr-runner-linux-${ARCH}.sha256"
mv "islandr-runner-linux-${ARCH}" /tmp/islandr-new

# 3. Swap the binary
sudo systemctl stop islandr
sudo install -o islandr -g islandr -m 0755 /tmp/islandr-new /opt/islandr/islandr
sudo systemctl start islandr

# 4. Confirm startup
sudo journalctl -u islandr -n 30
```

</details>

**Docker:**

```bash
docker compose pull
docker compose up -d
```

Flyway applies any pending database migrations automatically on startup.

---

## Uninstalling

**Export your peers first, or you lose them.** Islandr configures peers with
`wg set` and never writes `/etc/wireguard/<iface>.conf`, so the peers it manages
exist in its database and in kernel state — not in the file `wg-quick` reads.
Removing the service therefore leaves the peers that were already in your config
untouched and takes every peer Islandr created with it, at the latest on the next
interface restart.

Peers → **Export to wg0.conf** downloads them as `[Peer]` blocks. Append those to
`/etc/wireguard/<iface>.conf` (the export deliberately has no `[Interface]`
section, so nothing in your interface config is overwritten) and reload:

```bash
sudo systemctl restart wg-quick@wg0
sudo wg show wg0 peers          # every peer you appended is back, without Islandr
```

Also stop the nftables enforcement, which is not removed by deleting the
service — the ruleset stays in the kernel until it is flushed or the host
reboots:

```bash
sudo nft delete table inet islandr
```

**Native binary:**

```bash
# Stop and disable the service
sudo systemctl stop islandr
sudo systemctl disable islandr

# Stop and remove the fail-closed boot ruleset (ADR-0031). Leaving it enabled
# would drop all WireGuard forwarding on the next reboot, with no Islandr left
# to hand over to it.
sudo systemctl disable --now islandr-boot-firewall.service
sudo rm -f /etc/systemd/system/islandr-boot-firewall.service
sudo rm -rf /etc/islandr

# Remove service file and env file
sudo rm /etc/systemd/system/islandr.service
sudo rm /etc/default/islandr
sudo systemctl daemon-reload

# Remove sudoers rule and the helper it names
sudo rm /etc/sudoers.d/islandr
sudo rm -f /usr/local/libexec/islandr-wg

# Remove binary
sudo rm -rf /opt/islandr

# Remove data directory — contains the database and WireGuard private keys.
# Skip this if you want to keep your data for a reinstall.
sudo rm -rf /var/lib/islandr

# Remove system user
sudo userdel islandr
```

**Docker:**

```bash
docker compose down
docker rmi ghcr.io/chriscohnen/islandr:latest
```
