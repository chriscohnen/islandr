# What Islandr does today

The complete feature inventory — for checking whether Islandr already covers a
specific need. The short version of what the product *is* lives in the
[README](../README.md); what changed per release is in
[CHANGELOG.md](../CHANGELOG.md).

**Authentication & identity**
- Local admin (ENV-bootstrapped) *and* per-user local passwords (PBKDF2) — no external IdP required
- OIDC: Microsoft 365 / Entra ID and Google, fully GUI-configurable at runtime without a restart; one provider active at a time; an existing account links on first sign-on only by a verified e-mail address, and an admin can release a link, e.g. after switching provider
- **Account status from Entra ID (optional)** — a blocked or deleted Entra account is disabled here too, with its devices, by a comparison with Microsoft Graph every 5 to 60 minutes; off by default, needs `User.Read.All`, changes nothing on an error or a mass block, never switches anyone back on
- **Account status from Google Workspace (optional)** — the same for a suspended or archived Google account, by a comparison with the Workspace directory; uses the service account of the directory import ([how to](install/identity-google-workspace.md))
- Avatars: MS Graph photo → Google picture → Gravatar (opt-in) → deterministic initials
- **Security keys for the local recovery admin** — a "sign in with a security key" button next to the password on the login screen, registered and managed from Settings; issues the same session a password does, offered alongside it and never instead of it, several authenticators can be registered. A credential binds to a name, so a hub reached by IP cannot use them. If every authenticator is lost, `ISLANDR_WEBAUTHN_RESET=true` plus a restart clears them, audit-logged ([ADR-0028](adr/0028-webauthn-library-and-integration.md), [#67](https://github.com/chriscohnen/islandr/issues/67))

**Users, peers & devices**
- Users with roles, plus a default **Everyone** role every user belongs to
- **Enabling a disabled user** lists their switched-off devices and lets you choose which ones come back; none returns on its own
- **A stale-configuration hint** — "My access" tells a user when a device holds a configuration older than the networks it should reach, and offers the new one
- **Unknown peers are reported** — a peer that appears on the WireGuard interface without Islandr knowing it is reported once to the administrator, in the audit log and as the webhook event `wg.unmanaged_peer`
- Peers: client and site types, IPv4, **IPv6** or both, on a tunnel that carries IPv4, IPv6 or both; IP suggestion, CIDR-overlap validation, per-peer MTU
- Server-side keypairs or admin-imported public keys; **private-key retention** in three modes — `never` (default), `plaintext`, `encrypted` (AES-256-GCM)
- QR code + `.conf` download as a one-time secret; **import existing peers** from a live `wg0`
- **A pre-shared key for every new device by default**, from the admin dialog and from the self-service portal (switchable under Settings). A device without one is marked in the peer list and in "My access", where its owner can add one; rotating a device's key brings a fresh pre-shared key with it
- **Search in the peer list** by name, IP address, owner, routed network or public key
- **Admin-triggered key rotation** — regenerate a peer's keypair in place for compromised-device response, instead of deleting and recreating the peer; explicit confirmation required, rotation timestamps tracked separately for key and PSK ([#46](https://github.com/chriscohnen/islandr/issues/46))
- **Peer-Scheduler** — a recurring weekly time window that auto-enables/disables a peer, plus a terminal `validUntil` expiry that disables it for good regardless of any open window — closes the long-requested "contractor/trial device shouldn't need an admin to remember to remove it" ([#47](https://github.com/chriscohnen/islandr/issues/47), closes [#10](https://github.com/chriscohnen/islandr/issues/10))
- **Tri-state connection status** — Connected / Stale / Disconnected badges with absolute time thresholds, instead of a binary online/offline read of the last handshake
- **Dashboard status line** — "Everything is fine" or the list of things to check (offline site gateway, silent edge hub, firewall, backup, expiring certificates), each with a link to where it is fixed
- Approximate peer location from the endpoint IP; hub location editable in Settings
- A user can rename their own device, change its category, and remove it from **My access** without an admin — removal disables it immediately and hides the row, but only an admin's real delete removes it, so nothing is lost if that turns out to be the wrong call
- Sortable name, email and peer-count columns on the users list, on top of the existing quick search
- The connection heatmap shows whose peer it is — an owner's avatar in front of the name, since names are per-user and free-form and two people can both call a device "Laptop"

**Networks, resources & firewall**
- Sites and typed resources (computer, router, printer, NAS, camera, IoT, rack server, KVM host, access point, …) — a new type is a regex-and-GUI change, not a migration
- **Device discovery** — scan a site's own CIDR for live hosts, identify them by their open ports, and bulk-create resources from a reviewable list. Discovery also suggests a name from whatever the host is willing to tell it. How much that is varies a lot by device and by network: some answer with a proper hostname, some with a product label, plenty answer nothing at all and keep the typed baseline. It is a head start on filling in a scan result, not an inventory system. An open port is named from a bundled IANA-derived table rather than shown as a bare number — from the classpath, never over the network. Unprivileged sockets only, no new capabilities ([ADR-0014](adr/0014-device-discovery.md), [#45](https://github.com/chriscohnen/islandr/issues/45), [#48](https://github.com/chriscohnen/islandr/issues/48))
- **Port-range scan for a single resource** — the same unprivileged TCP scan as discovery, but for a resource that's already known: type a range (or leave it blank for the well-known ports plus everything the service table can name) and add a hit as a port with one click. TCP only, stated as such
- **MAC address and hardware vendor, where the device gives one up** — a resource can carry its MAC, and the vendor ("Ubiquiti Networks", "Raspberry Pi Foundation") is named from a table bundled with the binary, so no lookup leaves the host. Same caveat as the name suggestion: it works for some devices and not others, and less often the further the device sits from the hub. An **Identify** action retries it on demand for a resource that has none ([#76](https://github.com/chriscohnen/islandr/issues/76))
- Resource-level ACL: roles → resource grants, per port, port ranges, or all ports
- **Unknown ports: an "All ports" entry.** Tick *All ports* on a resource and a grant to it opens every port of that resource, including ones nobody listed. It is a per-resource choice, not a global switch, so existing grants keep their meaning. It also opens a `web-only` RDP port directly; the port dialog warns about that combination.
- **Resource-type ACL grants** — roles → every resource of a type at a site (e.g. "all printers in the home office"), additive to individual grants ([ADR-0022](adr/0022-acl-type-grants.md))
- **Microsoft 365 login is documented end to end** — registering the Entra ID app, the exact permissions Islandr needs and why, and the setup errors that never name their own cause ([docs/install/identity-microsoft365.md](install/identity-microsoft365.md)). The Identity page helps rather than assuming: the redirect URI is copyable with one click (with a fallback for a hub still reached over plain HTTP, which is exactly when an admin is configuring this), and the tenant field is labelled the way Entra labels it instead of the way the protocol does
- **Whole-network grants** — a role can be granted a whole site network at once, covering hosts added later. Deliberately coarse: always full access, no port scoping, and it reaches hosts Islandr has never been told about — use it where the network boundary already is the access boundary ([ADR-0029](adr/0029-whole-network-role-grants.md), [#78](https://github.com/chriscohnen/islandr/issues/78))
- **Direct user→resource grants** — grant one specific user access to a resource without a role, for one-off exceptions that don't warrant a new role ([ADR-0024](adr/0024-direct-user-resource-grants.md))
- **Site-to-site grants** — a site's gateway peer can itself be a grant subject, authorizing the whole site's CIDR (not just individual peers) to reach a resource, full-access or port-scoped ([#52](https://github.com/chriscohnen/islandr/issues/52))
- **Atlas view** — a global map of who/what can reach which resources across the whole tenant. Click a user, resource or site to narrow it down, drag to grant, revoke from the graph itself ([#49](https://github.com/chriscohnen/islandr/issues/49)). Clicking a line shows why it exists; "Review" lists resources and users without a grant, and grants that open a whole network
- **Network diagnostics from Atlas** — admin-triggered ping, tracepath, and mtr against a resource, a site's gateway peer, or any currently-connected client peer, run hub-side over an unprivileged shell (no `sudo`, no new capabilities). Results dock in a panel beside the graph and overlay the actual probed path (hub → site gateway → target) with live reachability/latency on the diagram itself ([ADR-0025](adr/0025-network-diagnostic-helpers.md), [#66](https://github.com/chriscohnen/islandr/issues/66))
- **World-map topology view** — sites, gateways and live tunnels on a geocoded map, alongside the existing network diagram ([#11](https://github.com/chriscohnen/islandr/issues/11), [ADR-0021](adr/0021-topology-world-map.md))
- **DNS resolver for resource names** — opt-in, hand-rolled UDP/TCP resolver authoritative for the managed resource zone (per-site subdomains), ACL-filtered per querying peer, everything else forwarded upstream unparsed ([ADR-0023](adr/0023-resource-dns-resolver-hand-rolled.md))
- **Dashboard traffic-tier topology** — network/topology links colour by actual traffic volume, not just handshake recency
- **External networks (partners)** — a site of kind *external* is a partner's public range that only admits fixed source addresses; it carries up to 16 address ranges, each routed to devices, masqueraded through the hub's own address and covered by grants like any network. Drawn in the topology with a dashed arrow from the hub; never scanned.
- **Wildcard names per resource** — a resource can also answer `<app>.<name>`, one level below its DNS name and aliases, for a host behind a reverse proxy that issues one name per app; an exact name elsewhere wins.
- **DNS history on the dashboard** — the DNS tile shows queries per minute for the last 30 minutes, split into answered locally and forwarded.
- nftables ruleset generation with atomic, cold-start-safe reload
- **TCP segment size is clamped for all traffic over the tunnel**, from the interface's MTU, so connections to partner networks or the internet through the hub no longer stall at the TLS handshake; no `TCPMSS` rule in `wg0.conf` is needed
- **Other firewalls on the hub are noticed** — if ufw, Docker or iptables-nft drop forwarded traffic by default, the Firewall page says so and, with ufw, shows the `ufw route allow` command for each partner range. Read-only: Islandr never changes those firewalls
- **Withdrawing access ends running sessions** — when a grant is removed or expires, or a reservation ends, an open RDP or SSH session through the tunnel stops with its next packet; connections that are still granted carry on ([ADR-0036](adr/0036-revocation-ends-running-connections.md))
- **Changes made outside Islandr are noticed** — if somebody adds or removes a rule in Islandr's own firewall table by hand, or `nft flush ruleset` wipes it, the Firewall page says so within a minute, along with an audit entry and the webhook event `firewall.drift`. Islandr reports it once and does not correct it; "Resync" does.
- **Docker without `NET_ADMIN`** — unprivileged container plus a host-side socket proxy ([ADR-0012](adr/0012-docker-socket-proxy.md))
- Enforcement state is always visible — direct, via proxy, or degraded. Nothing is ever silently unenforced
- Activity poller and live handshake indicators (last seen, endpoint, rx/tx)

**Edge hubs**
- **A second WireGuard hub at a remote site** — devices there dial the edge and reach the local network without their traffic crossing the world to the central hub and back. Users, roles, ACLs and the audit log stay on the central hub; the edge terminates tunnels, it does not hold policy
- **Off until switched on**, in the network settings. An installation with one hub never sees the concept: no menu entry, no selector, no extra column. The switch cannot be turned off again while edge hubs still exist
- **Shows whether an edge is reporting** — online, no current report (older than two minutes) or no report yet, in the edge hub list, the dashboard topology and the world map
- **A peer belongs to exactly one hub**, named when it is created. The one change possible later is a move from the central hub to an edge. Someone who works at two locations gets one device entry per location, each with its own key and address — which is also what keeps a compromised location from being a key to anywhere else, and what keeps the same address off two hubs at once
- **A site gateway can dial in at an edge too**, with the key it already has, and the networks behind it belong to that edge. Moving a gateway there moves its networks with it; the dialog names them before you save
- **An edge peer's configuration points at its edge** — that edge's endpoint and server key, and routes for only the networks it serves. The split-tunnel supernet is left out for such a peer, since at an edge it would route the other hubs' networks into a tunnel that cannot deliver them
- **An edge names the resolver its peers should use**, or none at all. The central hub's resolver is not reachable from an edge unless an operator built that path themselves, so it is never inherited
- **The central hub leaves an edge's peers alone** — they are not pushed onto its interface by the drift reconciler and not rendered into its ruleset, because traffic that never leaves the edge cannot be filtered at the hub
- **An edge reads what it is to serve** — its peers and an ordered list of who reaches what there, derived from the same grants as the central ruleset, with ports held back by a reservation or by browser-only RDP named as closed. Sharing an own device works on the central hub only
- **An edge can report connectivity for the peers connected to it**, so they leave "Disconnected" on the dashboard, and **read the preshared keys of the peers it may serve** — both scoped to that one edge, with a key bound elsewhere refused as if it held no scope at all
- **Drawn as its own node** on the radial topology diagram, with its sites and its peers around it, and on the geo map as a relationship to the central hub
- The self-service portal asks which location a new device is for — offering only locations where that person can actually reach something — and names the location of each device afterwards

An edge needs software that is not part of Islandr; the interface is
[documented](../src/main/resources/META-INF/resources/api/openapi.yml), and every
installation serves the same description at `/api/openapi.yml`.

**Self-service portal**
- Users enrol their own devices: platform → QR + `.conf` → first handshake. Key rotation, device list, access overview. Admins can switch it off
- **Own topology, geo-map, and activity heatmap** — the same visualisations the admin dashboard has, scoped to what the logged-in user can actually see, with their own devices and whether each is connected; the heatmap uses a GitHub-contributions layout (weekday × week) instead of the admin's peers × days table ([#43](https://github.com/chriscohnen/islandr/issues/43))
- **Quicklaunch** on granted resources: HTTP/HTTPS (with optional path prefix), RDP, VNC, SSH, SFTP, SMB, and IPP printer install via native URI handlers
- **A default user and more links on a port** — an SSH or SFTP port can carry a default account (Shift+click opens the link without it), SFTP can share the SSH port, a web port can list further links (a name and a path each), Alt+click opens a link by IP instead of its name, and the `ssh` and `sftp` commands can be copied
- **Browser-based RDP** (IronRDP WASM) — no client to install, ACL-gated, with per-port clipboard and file-transfer toggles and an optional `web-only` mode
- Platform-detected WireGuard client setup guide on first visit

**Operations**
- **Built-in TLS termination** — starts on a placeholder certificate, hot-swaps to your uploaded one at runtime, no reverse proxy required ([ADR-0015](adr/0015-builtin-tls-termination.md))
- **Network suggestions in Settings** — a split-tunnel supernet for your internal networks (wide or narrow, applied with one click) and, on a new install, a random VPN subnet in four sizes, each labelled with the number of devices it can hold; the VPN subnet is left out of AllowedIPs when the supernet already covers it
- **Automatic Let's Encrypt certificates** — set a domain and islandr requests, installs, and renews the certificate itself via a hand-rolled ACME client ([ADR-0019](adr/0019-acme-hand-rolled-client.md))
- **DNS-01 challenge** as an alternative to HTTP-01, including a manual no-API-token mode for registrars without a supported DNS API, and a way to keep the Cloudflare token out of your main zone ([ADR-0020](adr/0020-dns01-challenge-with-manual-mode.md), [#41](https://github.com/chriscohnen/islandr/issues/41))
- **CSR generation for the Origin Certificate** — generate a private key + certificate signing request in-app instead of shelling out to `openssl` ([#42](https://github.com/chriscohnen/islandr/issues/42))
- **Connection activity heatmap** — peers × days, coloured by traffic volume rather than plain presence, so a device gone quiet stands out at a glance and a hover shows connection duration or ↓/↑ MB. Site gateways are set apart from client devices, since a quiet day means something different for each
- Google Workspace user import (the service-account JSON is encrypted at rest)
- Audit log with cursor pagination and actor/action/target filters
- **The audit log cannot be deleted from the console or the API** — entries leave it only through a retention setting (keep everything by default, otherwise at least 30 days), and the removal is itself logged
- Config **export/import** as a JSON snapshot, with preview and confirm
- **External API for automation** — a separate, versioned `/api/external/v1` surface, authenticated by admin-issued API keys (one-time reveal, hashed at rest, instantly revocable) instead of a session cookie; a hand-written OpenAPI spec (`GET /api/openapi.yml`) documents it. Read access to peers, users, sites, resources, roles, effective grants and the audit log; a user or a single peer can be disabled. A port-limited grant carries its ports as values — transport included — not only as display labels, so it can be turned into a rule. Growing incrementally ([ADR-0026](adr/0026-external-api-facade.md), [#15](https://github.com/chriscohnen/islandr/issues/15))
- **Webhooks** — signed event notifications (HMAC) or Gotify pushes for peer connect/disconnect/enable/disable, ACL grant changes, backups failing, firewall apply failures, certificate renewals, device-discovery scans and user lifecycle (`user.created`, `user.updated`, `user.enabled`, `user.disabled`, `user.deleted`); each delivery is recorded and retried.
- On-demand update check — no telemetry, no background polling. Settings names the update command with a copy button, the rollback beside it, and whether a backup to roll back to actually exists; `update.sh` and `backup.sh` ship as release assets
- **Upgrades are a covered promise, not a hope** — `update.sh` backs up binary and database, verifies the checksum, watches the service come back and restores both if it does not. CI exercises that path, and the rollback, on every tag ([ADR-0033](adr/0033-what-1-0-promises.md))
- Bilingual UI, German default and English, switchable at runtime
