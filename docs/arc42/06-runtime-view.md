# 6. Runtime View

## 6.1 Peer Creation (Admin)

Felix clicks "Peer erstellen" for a user. The system generates a keypair, assigns an IP, persists the peer, adds it to WireGuard, and returns the QR + `.conf` — exactly once. nftables follows right after the commit (ADR-0037).

```mermaid
sequenceDiagram
    actor Felix as Admin (Felix)
    participant UI as Admin Console
    participant API as Islandr Backend
    participant DB as Database
    participant WG as WireGuard (wg CLI)
    participant NFT as nftables (nft CLI)

    Felix->>UI: clicks "Peer erstellen"
    UI->>API: POST /api/v1/users/{id}/peers { assignedIP, name }
    API->>API: generate keypair (server-side)
    API->>DB: validate IP ∈ subnet AND not already used
    API->>DB: INSERT peer (publicKey, assignedIP, enabled=true)
    API->>WG: wg set wg0 peer <pubKey> allowed-ips <IP>/32
    API->>DB: INSERT audit_log (actor, "peer.create", peer.id), COMMIT
    API-->>UI: 201 { peer, conf (string), qrPng (base64) }
    API-)NFT: in the background: recompute ruleset → nft -c -f → nft -f
    UI->>Felix: QR + .conf + amber "nur jetzt sichtbar" banner
    Note over Felix,UI: Private key is in the response body only.<br/>It is never stored (retention=never default).
```

## 6.2 ACL Change → Atomic nftables Reload

Felix edits grants in the ACL matrix. Cells turn amber (dirty). He clicks "Änderungen anwenden". The system saves the grants and answers. Then it recomputes the full ruleset in the background, validates it, and either applies it atomically or keeps the old one and shows the nft error (ADR-0037).

```mermaid
sequenceDiagram
    actor Felix
    participant UI as ACL Matrix
    participant API as Islandr Backend
    participant DB as Database
    participant FW as firewall-apply (one worker thread)
    participant NFT as nftables (nft CLI)

    Felix->>UI: toggles role grants (cells turn amber)
    Felix->>UI: clicks "Änderungen anwenden"
    UI->>API: PUT /api/v1/acl/matrix { grants: [{ roleId, resourceId, allPorts, portIds }] }
    API->>DB: UPDATE grants (full replace), INSERT audit_log, COMMIT
    API-)FW: something changed
    API-->>UI: 200 — saved
    Note over FW: changes arriving while it is busy<br/>are applied together in the next run
    FW->>DB: short transaction: load all enabled peers with users, roles, grants
    FW->>FW: build ruleset:<br/>one accept rule per (peer.ip, resource.ip, transport, port)
    FW->>NFT: write temp file, nft -c -f <tempfile> (no transaction open)
    alt validation ok
        FW->>NFT: nft -f <tempfile>
        NFT-->>FW: applied
        Note over NFT: open connections are checked<br/>against the new grants once (ADR-0036)
        FW->>DB: status OK, rule count, INSERT audit_log "firewall.apply_ok"
    else validation fails
        FW->>DB: status FAILED with nft stderr (rules unchanged),<br/>INSERT audit_log "firewall.apply_failed", webhook
        Note over FW: tried again every hour,<br/>webhook repeated while it still fails
    else unexpected error, e.g. database locked
        FW->>DB: status FAILED with the error, next try after 30 s
    end
    UI->>API: GET /api/v1/firewall { applying, status, stderr, … }
    UI->>Felix: "Wird angewendet …", then the outcome<br/>(a failure as a banner on every admin page)
```

## 6.3 End User Adds a Device

Lena opens the Self-Service Portal on her phone and adds a new device via the 3-step flow.

```mermaid
sequenceDiagram
    actor Lena as End User (Lena)
    participant Portal as Self-Service Portal
    participant API as Islandr Backend
    participant WG as WireGuard (wg CLI)
    participant Poller as Activity Poller (@Scheduled)

    Lena->>Portal: clicks "Neues Gerät hinzufügen"
    Portal->>Lena: Step 1 — pick platform (iOS / Android / macOS / Windows / Linux)
    Lena->>Portal: picks iOS, clicks "Weiter"
    Portal->>API: POST /api/v1/me/peers { platform: "ios", name: "iPhone" }
    API->>WG: add peer to wg0
    API-->>Portal: 201 { conf, qrPng }
    Portal->>Lena: Step 2 — QR code + "nur jetzt sichtbar" amber banner
    Lena->>Lena: scans QR with WireGuard iOS app, toggles VPN on
    loop every 5s (frontend polls)
        Portal->>API: GET /api/v1/me/peers/{id}
        API-->>Portal: { lastSeenAt: null }
    end
    Poller->>WG: wg show wg0 dump (every 30s)
    WG-->>Poller: handshake timestamp for Lena's peer
    Poller->>API: persist PeerActivitySample, update peer.lastSeenAt
    Portal->>API: GET /api/v1/me/peers/{id}
    API-->>Portal: { lastSeenAt: <timestamp> }
    Portal->>Lena: Step 3 — "Verbindung erkannt ✓"
```

## 6.4 Application Startup

On startup, Islandr runs the following initialization sequence (relevant for ops and troubleshooting):

1. **Flyway** — runs pending migration scripts against the configured datasource.
2. **AdminBootstrap** — if `ISLANDR_ADMIN_PASSWORD` is set and no admin user exists, creates the local admin.
3. **`tls` keystore** — loads the managed or uploaded certificate; where none exists and the hub has no domain, issues a self-signed certificate for `hub.<zone>` and the configured alias. Swappable later at runtime without a restart ([ADR-0015](../adr/0015-tls-certificate-management.md)).
4. **FirewallBootstrap** — reads current DB state and applies the full nftables ruleset (unless `islandr.firewall.boot-apply=false`), then removes the fail-closed boot table that has kept the hub from forwarding since before `wg-quick` ([ADR-0031](../adr/0031-fail-closed-boot-ruleset.md)).
5. **ActivityPoller** — starts the 30-second polling loop; `hosthealth` and, when enabled, the `acme` renewal check start on their own schedules, the latter 30 seconds later, when the hub answers HTTP-01 requests.
6. **`dns` resolver** — binds UDP/TCP 53 on the tunnel address only, when enabled in Settings.
7. **HTTP server** — Quarkus starts accepting requests on port 8080.

If FirewallBootstrap fails (nft not available, syntax error), Islandr logs the error and starts anyway — but the boot table is then **not** removed, so the hub stays closed rather than forwarding unfiltered. The failure is visible in the Admin Console dashboard.

## 6.5 OIDC Login Flow

Felix or Lena opens the Admin Console or Self-Service Portal and logs in via Microsoft 365 (or any configured OIDC provider). This scenario covers the `auth` and `identity` packages, which appear in the Chapter 5 building-block view but are absent from scenarios 6.1–6.4.

1. **Unauthenticated request** — `SessionFilter` detects no valid session, returns `302 → /auth/oidc/login?provider=<id>`.
2. **Authorization request** — `OidcAuthResource` (`auth` package) builds the OIDC authorization URL (client_id, redirect_uri, scope=openid profile email, nonce) and redirects the browser to the provider's authorization endpoint.
3. **Provider authentication** — the user authenticates at the provider (outside Islandr's control).
4. **Callback** — provider redirects to `GET /auth/oidc/callback?code=<code>&state=<state>`. `OidcAuthResource` verifies the `state` parameter against the nonce stored in the pre-auth session.
5. **Token exchange** — `OidcAuthResource` exchanges the authorization code for an ID token via the provider's token endpoint (back-channel HTTPS call).
6. **Token verification** — `IdTokenVerifier` (`identity` package) verifies the ID token: signature via `JwksCache` (cached JWKS from the provider's jwks_uri), expiry, audience, issuer, and nonce.
7. **User lookup / creation** — the verified subject claim is looked up in the `user` package. If no user exists for this OIDC subject, one is created (or the login is rejected if open registration is disabled in settings).
8. **Session creation** — `auth` package creates a session, writes it to the DB, sets an `HttpOnly` session cookie in the response.
9. **Audit log** — `AuditService.log(USER_LOGIN, actor=<subject>)` records the login event.
10. **Redirect to destination** — browser is redirected to the originally requested URL (or `/` as default).

**Error paths:**
- OIDC provider unreachable → token exchange fails → error page shown; local admin account unaffected (§8.5).
- JWKS fetch fails → `JwksCache` retries once before rejecting; transparent for short outages.
- User unknown and auto-registration disabled → login rejected; admin must create the user first.

> A PlantUML sequence diagram for this flow will be added when the project's diagram generation pipeline (`.github/workflows/docs.yml`) is extended to render sequence diagrams from `.puml` files under `docs/arc42/`.

## 6.6 Configuration without enforcement — Docker, proxy absent (v2)

This is the degraded-mode recovery scenario for the v2 Docker deployment (ADR-0012). The container runs the **configuration plane** even when the `islandr-proxy` socket is absent; the **enforcement plane** activates and reconciles once a proxy connects. It exercises the socket-client `WgAdapter`/`NftAdapter` in their degraded state and the reconcile-on-connect path (BR-027..031).

```mermaid
sequenceDiagram
    actor Op as Operator (Admin)
    participant GUI as Admin Console
    participant API as Islandr Backend
    participant ADP as Socket-client Adapter
    participant DB as Database
    participant PX as islandr-proxy (host)

    Note over API,PX: Container started via docker run, no proxy socket mounted
    API->>ADP: startup probe /run/islandr/proxy.sock
    ADP-->>API: unreachable → enforcement = UNAVAILABLE
    Op->>GUI: open console
    GUI->>Op: banner "Socket-Proxy nicht verfügbar" + install link
    Op->>GUI: apply ACL change
    GUI->>API: PUT /api/v1/roles/{id}/grants
    API->>DB: persist grants, mark pending
    API->>ADP: enforce ruleset
    ADP-->>API: UNAVAILABLE (not faked)
    API-->>GUI: 200 "gespeichert, noch nicht durchgesetzt"
    Note over Op,PX: Operator runs install.sh on host, mounts the socket
    Op->>PX: install.sh (user, sudoers, wg0, proxy + systemd units)
    API->>ADP: periodic probe
    ADP->>PX: connect /run/islandr/proxy.sock
    PX-->>ADP: ok
    ADP->>API: enforcement = RECONCILING
    API->>DB: load full state
    API->>ADP: full recompute → nft -f, wg set (pending applied)
    ADP->>PX: {op:nft_reload}, {op:wg_set_peer ...}
    PX-->>ADP: ok
    ADP-->>API: enforcement = ACTIVE
    API->>GUI: status active → banner clears
```

**Error/recovery characteristics:**
- The container never fails to boot because the proxy is missing — the config plane is independent of enforcement (BR-027).
- Degraded enforcement is honest: the adapter reports `UNAVAILABLE`, it does not fake success (BR-029, closes R-122). Contrast with the dev/CI mock adapter, which *does* fake success and is therefore never used in the published image.
- Recovery is automatic on proxy connect: a full recompute reconciles pending state (BR-030), consistent with the "always full ruleset replacement" rule (BR-025).
- If the host `nft` rejects the reconciled ruleset, enforcement state becomes `FAILED` and the previous host rules stay active — same failure handling as §6.2.
- Alternative exit: instead of installing the proxy, the operator can export the config as JSON and import it into a native install (ADR-0011) — see spec.md UC-04 extension 3a.

## 6.7 Device Discovery — scan a site's CIDR and bulk-import resources

Felix has just connected a new site (a `/24` with nine IP cameras) and does not want to type nine IP/name/port rows by hand. This scenario exercises the `discovery` building block end-to-end and its main error path (a precondition that fails before any probe is sent). It realises UC-05 / F-21 and Business Rules BR-032…BR-037 ([ADR-0014](../adr/0014-device-discovery.md)).

```mermaid
sequenceDiagram
    actor Fx as Felix (Admin)
    participant GUI as Admin Console
    participant API as DiscoveryResource
    participant JOB as DiscoveryJobs (in-memory)
    participant SC as DiscoveryScanner + HostProbe
    participant SITE as Site subnet (via wg route)
    participant DB as Database
    participant AUD as Audit log

    Fx->>GUI: open a site → "Geräte finden"
    GUI->>Fx: consent copy ("Hub baut TCP-Verbindungen zu <cidr> auf …")
    Fx->>GUI: Start scan
    GUI->>API: POST /sites/{id}/discovery/scan
    API->>DB: check preconditions (real scan + declared tunnel gateway → recent handshake? CIDR ≤ /22? no active scan?)
    alt precondition fails
        API-->>GUI: 409 + reason (e.g. "Gateway-Peer nicht verbunden")
        GUI->>Fx: inline error, no scan runs
    else preconditions met
        API->>AUD: discovery.scan_started (actor, site, cidr, host count)
        API->>JOB: create job (RUNNING), enumerate CidrHosts
        API-->>GUI: 202 { jobId }
        loop bounded concurrency, short per-host timeout
            SC->>SITE: TCP connect() probe-ports + connected-UDP probe
            SITE-->>SC: open / refused / timeout / ICMP port-unreachable
        end
        SC->>JOB: live hosts + openPorts + typeGuess
        loop poll until done
            GUI->>API: GET /scan/{jobId}
            API->>DB: mark alreadyRegistered per (site, ip)
            API-->>GUI: { state, done/total, hosts[] }
        end
        Fx->>GUI: tick 9 rows, adjust type/name
        GUI->>API: POST /discovery/import { hosts[] }
        API->>DB: create Resource rows, idempotent on (site, ip)
        API->>AUD: discovery.import (actor, site, created IPs)
        API-->>GUI: { imported: 9, skipped: 0 }
    end
```

**Error/recovery characteristics:**
- **Fail fast, before any packet** — a real scan whose declared tunnel gateway is stale, or a CIDR larger than `/22` are rejected with `409` and specific German copy (BR-034); no probe is sent (T-014). A scan still running for the same site is superseded (cancelled and replaced), so "scan again" never dead-ends. A site with no gateway peer is treated as hub-local and allowed (best-effort); mock mode skips the route check entirely so discovery is testable without WireGuard.
- **A scan that finds nothing is a result, not an error** — the job ends `done` with an empty list and the UI says so; discovery is best-effort and a fully-filtered host is invisible (R-140, §8.5).
- **Idempotent import** — re-importing a host already present as a `Resource` is a no-op (`skipped`), so a second scan+import never duplicates rows (BR-036).
- **Ephemeral jobs** — a hub restart mid-scan drops the in-memory job (TD-005); the operator simply re-runs it, which is cheap.
- **On the record** — scan start and import are both audited (BR-037, §8.4), because a scan reaches into a remote network.

## 6.8 An integration disables a leaver — external API, and the error path when it is off

An identity system notices that an employee has left and calls the external facade. This scenario exercises `external`, `apikey`, `user`, `peer`, `firewall` and `audit`, and it exists because the console path is not the only way state changes — a 1.0 stability promise covers this interface, so it has to be written down.

```mermaid
sequenceDiagram
    participant INT as API Consumer
    participant FLT as ExternalApiToggleFilter
    participant KEY as ApiKeyAuthFilter
    participant EXT as UserExternalResource
    participant SVC as UserAccessService
    participant WG as wg adapter
    participant FW as RulesetService
    participant AUD as Audit log

    INT->>FLT: PUT /api/external/v1/users/{id}/enabled { false }
    alt facade disabled in Settings
        FLT-->>INT: 404 — the interface does not exist while switched off
    else facade enabled
        FLT->>KEY: pass through
        alt key missing, unknown or revoked
            KEY-->>INT: 401
        else key valid
            KEY->>EXT: authenticated request, key recorded as used
            EXT->>SVC: disable user, cascade to their peers
            SVC->>WG: withdrawPeerAccess — remove each peer from the interface
            SVC->>AUD: user.disable + peer.disable per peer, actor = the key
            SVC-)FW: after the commit: recompute and reload the ruleset
            EXT-->>INT: 200 { enabled: false, peersDisabled: n }
        end
    end
```

**Error/recovery characteristics:**
- **Off means gone, not forbidden** — with the facade disabled the path answers `404`, so a scan of a hub that does not use the interface learns nothing about it.
- **One cascade, one implementation** — disabling runs through the same service the console uses. A second copy is exactly the defect #83 fixed in 0.22.0, where a duplicated grant query drifted and denied access the ruleset allowed.
- **Deliberately no delete** — the facade can disable, never remove. An identity system with a hiccup then costs an access outage, not lost history; the audit trail stays intact either way.
- **The key is the actor** — every mutation is audited against the key, not against a person, so the audit log distinguishes machine action from human action ([ADR-0026](../adr/0026-external-api-facade.md)).
- **A leaked key is admin-equivalent** (R-184) — there is no per-key scoping yet. That is the known cost of the current design, not an oversight.
