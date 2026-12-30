# Specification Supplement

Complements `prd.md` (personas, EARS requirements, domain model, happy-path flows) and `docs/arc42/` (architecture). This document covers what both lack: Business Rules with source locations, the Peer state machine, and Use Case extensions for error paths.

---

## 1. Business Rules

Each rule carries an ID used in test names and comments (`// BR-004`).

### 1.1 Peer creation and update

| ID | Rule | HTTP status on violation | Implemented in |
|---|---|---|---|
| BR-001 | `name` must not be blank | 400 | `PeerDto.CreateRequest:@NotBlank` |
| BR-002 | `assignedIp` and `assignedIpv6`, if given, must be syntactically valid IP addresses | 400 | `PeerDto.CreateRequest:@ValidIpAddress` → `IpAddressValidator` |
| BR-003 | `assignedIp`, if given, must be within `settings.wgSubnet` | 400 | `PeerService.validateAssignedIp()` → `IpSubnet.contains()` |
| BR-004 | `assignedIp` must not already be assigned to another peer (enabled or disabled) | 409 | `PeerService.validateAssignedIp()` → `Peer.count("assignedIp = ?1", ip)` |
| BR-005 | `assignedIpv6`, if provided, must be within `settings.wgSubnet6` | 400 | `PeerService.validateAssignedIpv6()` |
| BR-006 | An address requires the subnet of its family to be configured: `assignedIp` needs `settings.wgSubnet`, `assignedIpv6` needs `settings.wgSubnet6`. The same goes for asking for the next free one | 400 (412 for `next-ip`, `next-ip6`) | `PeerService.validateAssignedIp()`, `.validateAssignedIpv6()`, `.suggestNextIp()`, `.suggestNextIpv6()` |
| BR-007 | `publicKey` / `privateKey`, if provided, must be a 44-char Base64 WireGuard key | 400 | `PeerDto.CreateRequest:@Pattern(regexp = "^$\|^[A-Za-z0-9+/]{43}=$")` |
| BR-008 | When both `publicKey` and `privateKey` are provided, the derived public key must match the supplied `publicKey` | 400 | `PeerService.createForUser()` via `wg.derivePublicKey()` |
| BR-009 | Supplying `privateKey` without `publicKey` is rejected | 400 | `PeerService.createForUser()` |
| BR-010 | `type` must be `client` or `site`; defaults to `client` when omitted | 400 | `PeerDto:@Pattern` + `PeerDto.resolvedType()` |
| BR-011 | `siteAllowedCidrs` is only meaningful for `type=site` peers | 400 | `PeerService.createForUser()` |
| BR-012 | `deviceType`, if provided, must be one of: `laptop`, `desktop`, `mobile`, `tablet`, `server`, `other` | 400 | `PeerDto:@Pattern` |
| BR-013 | `mtu`, if provided on update, must be 576–65535 | 400 | `PeerDto.UpdateRequest:@Min(576) @Max(65535)` |

### 1.2 Site peer CIDR validation

All checks run in `PeerService.validateSiteCidrs()`.

| ID | Rule | HTTP status on violation | Implemented in |
|---|---|---|---|
| BR-014 | Each entry in `siteAllowedCidrs` must be a valid CIDR | 400 | `IpSubnet.parse()` |
| BR-015 | Site CIDRs must not overlap a tunnel subnet, `settings.wgSubnet` or `settings.wgSubnet6` | 400 | `PeerService.validateSiteCidrs()` → `IpSubnet.overlaps()` |
| BR-016 | CIDRs within the same `siteAllowedCidrs` list must not overlap each other | 400 | pairwise `IpSubnet.overlaps()` |
| BR-017 | Site CIDRs must not overlap CIDRs already declared on any other site peer | 400 | `Peer.list("type = ?1", "site")` → pairwise `IpSubnet.overlaps()` |

### 1.3 ACL resources and ports

| ID | Rule | HTTP status on violation | Implemented in |
|---|---|---|---|
| BR-018 | Resource IP must be a valid IP address | 400 | `ResourceDto:@ValidIpAddress` |
| BR-019 | Resource port must be 0–65535 | 400 | `ResourceDto:@Min(0) @Max(65535)` |
| BR-020 | Resource transport must be `tcp`, `udp`, or `both` | 400 | `ResourceDto:@Pattern(regexp = "^(tcp\|udp\|both)$")` |

### 1.4 Private key retention

| ID | Rule | HTTP status on violation | Implemented in |
|---|---|---|---|
| BR-021 | Retention mode `never` (default): the private key is never written to the database | — | `PeerService.createForUser()`: `peer.privateKeyPem` stays null |
| BR-022 | Retention mode `encrypted`: `EncryptionService` must be configured (key loaded); if not, creation fails with a plain-text reason in the body | 503 | `PeerService.createForUser()` → `encryptionKeyMissing()` |
| BR-023 | The private key is returned in the creation response exactly once; it is absent from all subsequent reads | — | `PeerDto.CreateResponse` / `PeerDto.Response.from()` |
| BR-038 | Settings refuse retention mode `encrypted` while no encryption key is loaded, on every save and from every previous mode | 400 | `SettingsService.update()` |
| BR-055 | A backup in a bucket can be restored on a hub with another `ISLANDR_ENCRYPTION_KEY`: values the database holds encrypted are readable inside the encrypted file, and the restoring hub stores them encrypted with its own key. Without a key it stores no device keys. The configuration export keeps them encrypted. What a hub cannot read after a restore or import is named in the answer (`unreadable`, counted by `table.column`) and kept, so that the old key makes it readable again; a request that needs such a value is refused with the cause | 409 | `ConfigTables.dumpForEncryptedFile()` and `restore()`, `UnreadableSecretMapper`, ADR-0038; `BackupOntoAnotherHubTest` |
| BR-056 | With the account status comparison switched on (off by default, 5 to 60 minutes), a user whose account at the identity provider is blocked is disabled here with their devices. Blocked means: at Entra ID blocked, or deleted if looked up by object id; in Google Workspace suspended or archived. An account that is not found changes nothing and is counted as not checked. Any error ends the run without a change; five or more blocked accounts that are more than half of those checked are reported and not applied; nobody is ever switched on. It runs only while that provider is the active one. With Google, users not linked to any provider are compared by address too, unless they have a local password | 409 (compare now, while off or not set up) | `AccountSync`, `EntraAccountSync`, `GoogleAccountSync`; `EntraAccountSyncTest`, `GoogleAccountSyncTest` |
| BR-057 | Once `ISLANDR_ENCRYPTION_KEY` is set, no secret stays readable that is encrypted on save: at every start the hub encrypts what an earlier start without a key left as it was (backup access and backup key, TLS and ACME keys, DNS token, Google service account, key of the Entra certificate). Device keys follow the retention setting and are included only in mode `encrypted`. A key that cannot be used changes nothing and does not stop the start. Client secrets of identity providers and webhook secrets are stored as they are | — | `StoredSecretsEncryption`; `StoredSecretsEncryptionTest` |

### 1.5 Firewall

| ID | Rule | HTTP status on violation | Implemented in |
|---|---|---|---|
| BR-024 | The nftables ruleset is validated with `nft -c -f` before being applied; on validation failure the previous active ruleset stays unchanged and `FirewallState.lastStatus` is set to `FAILED` | — (async state) | `RulesetService.push()` → `adapter.validate()` |
| BR-025 | nftables apply is always a full ruleset replacement; partial updates are never issued | — | `RulesetService` design: `adapter.apply(snap.rulesetText())` |
| BR-039 | Withdrawing access ends running connections: after a change of the grants, the next client packet of an open connection is checked against the current grants; a connection no grant covers is dropped in both directions | — | `RuleBuilder.establishedRules()`, ADR-0036; `FirewallTest` |
| BR-040 | A change is saved first; the firewall follows after the commit, in the background. Changes that arrive while an apply is running are applied together in the next one. A rolled-back change applies nothing. No database transaction is open while `nft` runs | — (async state) | `RulesetService.requestApply()`, ADR-0037; `RulesetBackgroundApplyTest` |
| BR-041 | While the ruleset is refused, the previous one stays active as a whole, every admin page shows a banner, and every hour (`islandr.firewall.failure-reminder`) the apply is tried again; if it still fails, the webhook `firewall.apply_failed` is sent again with `stillFailing: true` | — (async state) | `RulesetService.tryAgainAndRemind()`, `EnforcementResource`; `FirewallApplyFailedWebhookTest` |
| BR-042 | After every apply Islandr remembers how the kernel lists `inet islandr` and compares once a minute (`islandr.firewall.drift-check-interval`). A difference is reported once per change (audit and webhook `firewall.drift`, Firewall page) and never corrected. Chains and sets Islandr did not create are named, because an apply does not remove them. Without the right to read the kernel ruleset the state is "unchecked"; while firewall writes are paused, "paused". The host proxy (container installs) applies regardless of that setting, so there the check always runs | — (async state) | `RulesetDriftCheck`; `RulesetDriftCheckTest` |
| BR-054 | "Pause firewall writes" exists only where it holds something back, on a native install. Behind the host proxy of a container install every change is applied, whatever the stored value says (it is on by default). There the settings do not offer the switch, no page reports a pause, and peers missing from the interface are put back | — | `WritePause`, asked by the settings, the dashboard, the Firewall page, `RulesetDriftCheck`, `PendingPeerRemovals` and `ActivityPoller` |
| BR-043 | The dashboard lists only conditions that are never normal: an enabled site gateway without a handshake for 5 minutes (longer if its keepalive is longer; never when its keepalive is off), an edge hub that stopped reporting (one that is switched off only while something enabled still dials in there), an unreachable, failed or changed firewall, a failed backup or one more than an hour overdue, a console or Entra certificate with less than 30 days left (ACME: only once its renewal has failed for days). A device that is not connected is not listed. Where one cause explains the rest, only the cause is named: no gateway is called offline while the hub it dials in at cannot see it or, for an edge hub, is not reporting, and none for a network assigned to an edge hub while its gateway is still assigned to the central one | — | `OperationsCheck`, `GET /api/v1/dashboard/operations`; `OperationsCheckTest` |
| BR-044 | Deleting a user takes every device of theirs off the WireGuard interface before the rows go, and the audit entry names the devices. If the interface cannot be reached, the user is deleted anyway and the removal is retried until it succeeds | — | `UserAccessService.deleteDevices`, `PendingPeerRemovals`; `UserDeleteRemovesDevicesTest` |
| BR-045 | A network is served by the hub its gateway dials in at. Moving a gateway from the central hub to an edge hub moves its networks in the same transaction and keeps its key and address; from an edge hub there is no move. A network saved with a gateway at an edge hub belongs to that edge; naming another one is refused. The central hub renders no site-direct grants for such a network and does not scan it unless told to | 409 (move away from an edge, scan), 400 (another edge) | `PeerService.moveToHub()`, `SiteService.edgeHubFor()`, `RuleBuilder`; `GatewayAtEdgeTest` |
| BR-046 | The plan of an edge hub names its enabled peers and who reaches what there, derived from the same ordered flows as the central ruleset: the first match decides, what is not named is denied. In it: role, direct, type and whole-network grants and site-direct grants, from peers and gateways at this edge to networks at this edge; closed ports (reservation, web-only RDP) as a deny ahead of the wider allow. Not in it: anything at another hub, sharing an own device, a target outside the networks it names. The serial rises when the content changes and only then | — | `EdgePlans`, `RuleBuilder.flowsAtEdge()`; `EdgePlanFlowsTest`, `EdgePlanGoldenTest`, `RulesetGoldenTest` |
| BR-047 | Switching an edge hub off only stops offering it for new devices, in the console and in the portal. Devices and gateways already there keep their connection and their rules: the plan is served unchanged, and the dashboard still reports when the edge falls silent. Access is withdrawn at the device or the grant | 400 (portal: adding a device at a hub that is switched off) | `MyPeerResource.edgeOptionsFor()`, `EdgePlans`, `OperationsCheck`; `MyPeerEdgeOptionsTest`, `EdgePlanFlowsTest`, `OperationsCheckTest` |
| BR-048 | A peer has at least one address, IPv4 or IPv6, and each is given out once, whatever its spelling. An edit that leaves out `assignedIp` keeps it, an empty one removes it, and the last address cannot be removed. The import offers a peer found on the interface only if it would be accepted, and names the reason otherwise | 400 (no address), 409 (address taken) | `PeerService.requireAnAddress()`, `.validateAssignedIpv6()`, `.importBlockedReason()`, `V115`; `PeerWithoutIpv4Test`, `V115PeerIpv4OptionalTest`, `DnsAddressFamilyTest` |
| BR-049 | The tunnel has at least one subnet, IPv4 (`wgSubnet`) or IPv6 (`wgSubnet6`), and each field takes only its own family. In the settings a missing `wgSubnet` keeps the current one and an empty one removes it; `wgSubnet6` is removed by either. A subnet cannot be removed while a peer has its only address in it; the answer names up to five of them. Changing a subnet stays possible, and a peer with both addresses keeps the one that is no longer served until somebody removes it. A configuration import without any subnet changes nothing | 400 (no subnet, wrong family, import), 409 (peers without another address) | `SettingsService.requireTunnelSubnet()`, `.refuseIfPeersLoseTheirAddress()`, `ConfigService`, `V116`; `TunnelSubnetTest`, `ConfigImportValidationTest`, `V116HubIpv4OptionalTest` |
| BR-050 | A device is given what its address family can reach. The hub has one address per subnet, the first one in it, and the resolver listens on each. The DNS line of a configuration names the IPv4 one, or the IPv6 one for a device without IPv4. A split tunnel lists no IPv4 network when the hub or the device has no IPv4, so an IPv4 `splitSupernet` has no effect there; a full tunnel is the default route of every family the hub carries, whatever the device has. `MANUAL` is taken as typed. An address the resolver could not open is reported as silent, and an address that is no longer wanted is released only once all wanted ones are open | — | `Settings.hubIp4()`, `.hubIp6()`, `.effectiveClientDns()`, `AllowedIpsCalculator`, `DnsResolverService.reconcile()`; `EffectiveClientDnsTest`, `AllowedIpsCalculatorTest`, `HubWithoutIpv4Test`, `DnsBothFamiliesTest` |
| BR-051 | The switch that lets users share a port on their own device with a colleague governs the shares that exist, not only new ones. While it is off, no share opens anything: not in the ruleset, not in DNS. Switching it off ends every running share, and the audit log says how many; switching it on again brings none back. An imported configuration carries its own shares and its own switch, and the switch decides | — | `PeerSelfShare.live()`, `PeerSelfShareService.switched()`; `PeerSelfShareSwitchTest` |
| BR-052 | A TXT value shown to the admin for a certificate over DNS-01 by hand stays the same for as long as it can still lead to a certificate. The renewal check asks the ACME server about the waiting order and places a new one only when the server has rejected, finished or dropped it; without an answer the value stays. It does not hold up a renewal by another method or for another domain. Waiting for the record is not reported as a renewed certificate. The check runs 30 seconds after the start and then once a day, never during the start | — | `AcmeService.renewalDue()`, `AcmeRenewalScheduler`; `AcmeRenewalSchedulerTest` |

### 1.6 Audit

| ID | Rule | HTTP status on violation | Implemented in |
|---|---|---|---|
| BR-026 | Every mutating API action writes an audit log entry before returning | — | `AuditService` called in each `*Resource.java` (not in `*Service.java`) |
| BR-053 | Deleting a role, a user, a network or a resource takes memberships and grants with it. The entry for the deletion names them, with their count and the names of that moment: a role's members and grants; a user's roles, direct grants, open reservations and running port shares; the grants on a network and those the network itself had; who reached a resource. Nothing is left out because a list is empty | — | `DeletionAudit`, called before the delete in `RoleResource`, `UserResource`, `SiteResource`, `ResourceResource` |

### 1.7 Proxy enforcement availability (v2 — ADR-0012)

These rules govern the v2 Docker deployment, where enforcement runs through `islandr-proxy`. Source locations are planned, not yet implemented.

| ID | Rule | Status | Source location |
|----|------|--------|-----------------|
| BR-027 | The container starts and serves the configuration plane (GUI, CRUD, JSON export/import) regardless of proxy-socket availability | — | v2 — socket-client adapter startup probe (planned) |
| BR-028 | While the proxy socket is absent or unreachable, an enforcing operation (`nft` apply, `wg set`) is persisted as **pending** and the config write still returns success | 200/201 | v2 — degraded adapter (planned) |
| BR-029 | The degraded adapter never reports a fake success for an enforcing operation; enforcement state stays `unavailable` until a proxy connects (closes R-122) | — | v2 — degraded adapter (planned) |
| BR-030 | On proxy (re)connect, pending configuration is reconciled via a full recompute and applied before enforcement state becomes `active` | — | v2 — reconcile-on-connect (planned) |
| BR-031 | Proxy availability is exposed via the API; while degraded the GUI shows an "enforcement unavailable" banner with install instructions | — | v2 — health endpoint + GUI banner (planned) |

### 1.8 Device discovery (0.12.0 — ADR-0014)

| ID | Rule | HTTP status on violation | Implemented in |
|----|------|--------------------------|-----------------|
| BR-032 | Host liveness is established with unprivileged sockets only — TCP `connect()` to a fixed probe-port set and a connected-`DatagramSocket` ICMP port-unreachable probe; no raw socket, no `CAP_NET_RAW`, no new `sudoers` entry | — | `HostProbe` (TCP `connect`, `DatagramSocket.connect` + `PortUnreachableException`) |
| BR-033 | A scan targets only the site's own declared CIDR (no free-text range) and rejects a CIDR that resolves to more than 1024 hosts (larger than `/22`) | 409 | `DiscoveryResource.scan()`; `CidrHosts.hosts()` (cap + IPv4-only) |
| BR-034 | A **real** scan of a site that declares a gateway peer requires that peer to have a recent handshake (within 3 min); a site with no gateway peer is treated as directly reachable and allowed; in mock mode the route check is skipped. A scan still running for the site is **superseded** (cancelled and replaced), keeping one active scan per site | 409 on a stale/oversized CIDR (404 if the site does not exist) | `DiscoveryResource.requireScanReachable()`; `DiscoveryJobs.start()` / `isRealScan()` |
| BR-035 | Each discovered live host carries its open ports and a pre-filled resource-type guess derived from those ports; the guess is editable before import and `unknown` is a review-only sentinel, never persisted as a resource type | — | `TypeFingerprint.guess()`; `DiscoveryDto.HostView` |
| BR-036 | Import is transactional and idempotent on `(site, ip)` — importing a host already registered as a resource is a no-op counted as `skipped` | 200 | `DiscoveryResource.import()` (`@Transactional`, `Resource.count("siteId=?1 and ip=?2")`) |
| BR-037 | Scan start and import are written to the append-only audit log (`discovery.scan_started`, `discovery.import`) with actor, site, and the CIDR / created IPs | — | `DiscoveryResource` → `AuditService.logEvent()` |

---

## 2. Peer State Machine

A `Peer` entity has one boolean field, `enabled`. Combined with wg registration and nftables inclusion, the effective states are:

```
                         POST /users/{id}/peers
                                  │
                                  ▼
                            ┌─────────┐
                ┌──────────►│ enabled │◄───────────────────┐
                │           └────┬────┘                    │
   PUT enabled=true              │ PUT enabled=false        │
   (wg.setPeer)                  │ (wg.removePeer)          │
                │                ▼                          │
           ┌────┴────┐    ┌──────────┐   PUT enabled=true  │
           │ deleted │    │ disabled │ ──────────────────► (enabled)
           └─────────┘    └────┬─────┘
                               │ DELETE /peers/{id}
                               ▼
                          ┌─────────┐
                          │ deleted │
                          └─────────┘
```

**Transition guards and side-effects:**

| From | To | Trigger | Side-effects |
|---|---|---|---|
| — | enabled | `PeerService.createForUser()` | `wg.setPeer()` + nftables recompute after the commit (BR-040) + `audit.logCreate()` |
| enabled | disabled | `PeerService.setEnabled(false)` + `PeerResource.recomputeFromHook()` | `wg.removePeer()` + nftables recompute + `audit.logUpdate()` |
| disabled | enabled | `PeerService.setEnabled(true)` + `PeerResource.recomputeFromHook()` | `wg.setPeer()` + nftables recompute + `audit.logUpdate()` |
| enabled | deleted | `PeerService.delete()` + `PeerResource.recomputeFromHook()` | `wg.removePeer()` + nftables recompute + `audit.logDelete()` + hard-delete DB row |
| disabled | deleted | `PeerService.delete()` + `PeerResource.recomputeFromHook()` | `wg.removePeer()` (may warn if peer not in wg) + nftables recompute + `audit.logDelete()` + hard-delete DB row |

**Notes:**
- `PeerService.delete()` calls `wg.removePeer()` regardless of `enabled` state and logs a warning (not error) if it fails; the DB row is deleted either way.
- The nftables recompute runs after the commit (BR-040). Failures set `FirewallState.lastStatus = FAILED` and log to audit; they never undo the change.
- Deleting a user runs `PeerService.delete()` for each of their devices first (BR-044). The foreign key alone would remove the rows and leave the keys on the interface.
- The audit log is the only durable record of deleted peers. The DB row is gone after deletion.

---

## 3. Use Cases (Cockburn Fully Dressed — error paths only)

The happy paths for UC-01/02/03 are in `docs/prd.md` §8. This section adds the extensions (error paths and alternatives).

### UC-01: Admin creates peer

**Primary Actor:** Admin  
**Trigger:** `POST /api/v1/users/{userId}/peers` or `POST /api/v1/peers`  
**PRD reference:** PRD §8 — Peer-Erstellung

**Extensions (numbered to match the main success scenario in PRD):**

- **1a.** Request body fails bean validation (BR-001/002/007/010/012) → 400; response body contains constraint violation details. No side-effect.
- **2a.** `assignedIp` outside `wgSubnet` (BR-003), or no address at all (BR-048) → 400; `PeerService` throws `BadRequestException`.
- **2b.** `assignedIp` already taken (BR-004) → 409; error message includes the conflicting IP but not the other peer's name (limitation).
- **2c.** `siteAllowedCidrs` validation fails (BR-014..017) → 400; `PeerService.validateSiteCidrs()` message names the conflicting CIDR.
- **3a.** `publicKey`/`privateKey` mismatch (BR-008) → 400. Keypair derivation uses `wg.derivePublicKey()`; if the `wg` binary is unavailable the mismatch check is skipped with a warning.
- **4a.** `wg.setPeer()` fails → `PeerService` catches `RuntimeException`, rolls back the DB transaction (Panache @Transactional), returns 500. No DB row created.
- **5a.** nftables validation fails after successful `wg.setPeer()` → the API has already answered 200/201 with the full peer response (BR-040); peer is in DB + wg but not in nftables rules; firewall state is set to `FAILED`; old ruleset stays active. Failure logged to audit as `firewall.apply_failed`.
- **5b.** nftables apply succeeds but `wg.setPeer()` failed earlier in another call-path: not possible — `wg.setPeer()` failure rolls back the whole transaction (step 4a).
- **Retention edge cases:**
  - Retention `encrypted` but no key loaded (BR-022) → 500 before peer is persisted.
  - Retention `never` but caller supplied `privateKey` → key is accepted, used to set up the WireGuard peer, and returned in response, but NOT stored (BR-021).

### UC-02: Admin changes ACL grants

**Primary Actor:** Admin  
**Trigger:** `PUT /api/v1/acl/matrix`  
**PRD reference:** PRD §8 — ACL-Verwaltung

**Extensions:**

- **2a.** No enabled peers with the affected role → nftables recompute produces an empty section for that role; no error.
- **3a.** nftables validation fails after DB grant update → the grants are committed and the API has already answered 200 with the updated grant state (BR-040); old firewall rules remain active; `FirewallState.lastStatus = FAILED`. Failure logged to audit as `firewall.apply_failed`.
- **3b.** Concurrent grant update by a second admin → last writer wins; nftables reflects the final DB state after the second write's recompute.

### UC-03: End user adds device (Self-Service Portal)

**Primary Actor:** End user (OIDC-authenticated)  
**Trigger:** `POST /api/v1/me/peers` (via `MyPeerResource`)  
**PRD reference:** PRD §8 — Gerät hinzufügen (Portal)

**Extensions:**

- **0a.** OIDC provider unavailable at login time → `OidcLoginService` returns error; portal login page displays a generic error; local admin account is unaffected.
- **0b.** OIDC token is expired or signature invalid → `SessionFilter` returns 401; portal redirects to login.
- **1a.** Requested `assignedIp` already taken (BR-004) → 409. The portal UI must instruct the user to contact their admin; there is no auto-assignment of free IPs.
- **1b.** Requested `assignedIp` outside subnet (BR-003) → 400. Same resolution as 1a.
- **4a.** `wg.setPeer()` fails → 500; no DB row created. User sees a generic error and may retry.
- **5a.** nftables recompute fails → same as UC-01 extension 5a. Peer is created, but traffic is governed by the previous firewall state until the next successful recompute.

### UC-04: Operator configures islandr in Docker without the proxy (v2)

**Primary Actor:** Operator (admin)  
**Trigger:** container started via `docker run` with no `islandr-proxy` socket mounted  
**ADR reference:** ADR-0012 — configuration plane vs enforcement plane  
**Scope:** v2 (planned) — there is no PRD happy path yet, so the main scenario is given here.

**Main Success Scenario:**

1. The container boots; the socket-client adapter probes `/run/islandr/proxy.sock`, finds it absent, and sets enforcement state to `unavailable` (BR-027).
2. The operator opens the GUI and sees an "enforcement unavailable" banner linking to the install instructions (BR-031).
3. The operator configures peers, users, groups, and ACLs. Each change is persisted and marked pending; the API returns success with a "saved, not yet enforced" indication (BR-028). No enforcing call is faked (BR-029).
4. The operator runs `install.sh` on the host to bring up the proxy, then mounts its socket into the same container.
5. The adapter reconnects, reconciles the pending configuration via a full recompute, and applies it; enforcement state becomes `active` and the banner clears (BR-030).

**Extensions:**

- **1a.** Proxy socket present but unreachable (proxy crashed) → same degraded state as step 1; the adapter retries on each enforcing operation and on a periodic probe.
- **3a.** Operator prefers native operation → exports the full config as JSON (`GET /api/v1/admin/config/export`) and imports it into a native islandr install that already holds privilege; the container is then discarded.
- **5a.** Reconcile fails (the host `nft` rejects the computed ruleset) → enforcement state is `failed`, the previous host ruleset stays active, and the failure surfaces in the dashboard and audit log (consistent with §6.2 / BR-024).

**Postconditions:**

- **Success:** the configuration built while degraded is enforced on the host; enforcement state `active`.
- **Degraded (no proxy):** all configuration is persisted and exportable; nothing is enforced, and the GUI says so — no silent gap (R-122).

---

### UC-05: Admin discovers devices in a site and bulk-imports them (0.12.0)

**Primary Actor:** Admin (Felix)  
**Trigger:** admin opens a site with a connected gateway and clicks "Geräte finden"  
**ADR reference:** ADR-0014 — device discovery by unprivileged CIDR scan  
**PRD happy path:** F-21 (this section covers the error paths).

**Main Success Scenario (abbrev.):** preconditions pass → scan enumerates the site CIDR with unprivileged probes → admin reviews the live-host list with per-host type guesses → admin imports the selection → resources are created and the scan start + import are audited.

**Extensions (error paths):**

- **1a.** Real scan of a site that declares a gateway peer whose handshake is stale → `POST …/discovery/scan` returns **409** with German copy naming the cause; no probe is sent (BR-034). *(A site with no gateway peer is allowed — treated as hub-local, best-effort; mock mode skips the check.)*
- **1b.** Site's CIDR is larger than `/22` (> 1024 hosts) → **409**; the scan is refused before enumeration (BR-033).
- **1c.** A scan is already running for the site → the running job is **superseded** (cancelled and replaced) and a fresh scan starts; there is no dead-end 409 (BR-034).
- **1d.** The site does not exist → **404** (BR-034).
- **2a.** The scan completes but no host answers (all filtered / ICMP-dropped) → job state `done` with an empty host list; the UI states discovery is best-effort and offers manual add — not an error (R-140).
- **3a.** Actor is not an admin → **403** on every discovery endpoint (T-005).
- **4a.** Import includes a host already registered as a resource for the site → that host is a no-op, counted as `skipped`; a second scan+import never duplicates a resource (BR-036).
- **4b.** Import carries a type outside the allowlist (e.g. the `unknown` sentinel) → **400**; nothing is created (BR-035).
- **∗.** Hub restarts mid-scan → the in-memory job is lost; the admin re-runs the scan, which is cheap and whose import is idempotent (TD-005).

**Postconditions:**

- **Success:** the selected hosts exist as `Resource` rows in the site; scan start and import are in the audit log.
- **Any rejection:** no resource is created and no probe traffic beyond what already completed is emitted.

---

## 4. Acceptance Criteria (Gherkin — error paths not covered by existing tests)

These scenarios are not currently covered by integration tests and represent known gaps.

```gherkin
Feature: Peer IP conflict

  Scenario: Admin creates peer with already-assigned IP (BR-004)
    Given a peer exists with assignedIp "10.8.0.5"
    When an admin sends POST /api/v1/peers with assignedIp "10.8.0.5"
    Then the server responds with 409
    And the response body contains "already assigned"

  Scenario: Admin updates a peer to the same IP as an existing peer (BR-004)
    Given peer A has assignedIp "10.8.0.5" and peer B has assignedIp "10.8.0.6"
    When an admin sends PUT /api/v1/peers/{B.id} with assignedIp "10.8.0.5"
    Then the server responds with 409


Feature: nftables failure is non-fatal on peer create

  Scenario: nftables validation fails after successful wg registration (BR-024)
    Given MockNftablesAdapter is configured to fail validation
    When an admin creates a new peer
    Then the API response is 200 with the peer data
    And the peer exists in the database
    And FirewallState.lastStatus is "FAILED"
    And an audit entry "firewall.apply_failed" is written


Feature: Private key retention

  Scenario: Retention mode "never" — private key not stored (BR-021)
    Given settings.privateKeyRetention is "never"
    When an admin creates a new peer (server-generated keypair)
    Then the creation response includes the private key
    And a subsequent GET /api/v1/peers/{id} does not include the private key
    And the database column peer.private_key_pem is NULL

  Scenario: Retention mode "encrypted" without key configured (BR-022)
    Given settings.privateKeyRetention is "encrypted"
    And EncryptionService is not configured (no ISLANDR_ENCRYPTION_KEY)
    When an admin creates a new peer
    Then the server responds with 503
    And the response body names the missing encryption key
    And no peer row is created in the database

  Scenario: Switching to "encrypted" without key configured (BR-038)
    Given settings.privateKeyRetention is "never"
    And EncryptionService is not configured (no ISLANDR_ENCRYPTION_KEY)
    When an admin saves the settings with privateKeyRetention "encrypted"
    Then the server responds with 400
    And settings.privateKeyRetention stays "never"


Feature: Site CIDR overlap

  Scenario: New site peer CIDRs overlap an existing site peer (BR-017)
    Given site peer "Office A" declares siteAllowedCidrs "192.168.10.0/24"
    When an admin creates a new site peer with siteAllowedCidrs "192.168.10.0/28"
    Then the server responds with 400
    And the error message references "Office A"


Feature: Enforcement degraded mode (v2 — ADR-0012)

  Scenario: Container boots without a proxy (BR-027, BR-031)
    Given the container is started with no proxy socket mounted
    When an admin opens the GUI
    Then the GUI is reachable
    And an "enforcement unavailable" banner with install instructions is shown

  Scenario: ACL change is saved but not enforced while degraded (BR-028, BR-029)
    Given the proxy socket is unavailable
    When an admin applies an ACL change
    Then the change is persisted and marked pending
    And the API response indicates "saved, not yet enforced"
    And no enforcing wg/nft call reports a fake success

  Scenario: Pending config is reconciled on proxy connect (BR-030)
    Given pending configuration exists from degraded mode
    When the proxy socket becomes available
    Then islandr recomputes and applies the full ruleset
    And enforcement state becomes "active"
    And the "enforcement unavailable" banner clears


Feature: Device discovery (0.12.0 — ADR-0014)

  Scenario: Hub-local site with no gateway peer is scannable in mock mode (BR-034)
    Given a site "disco-nogw" with a CIDR but no gateway peer
    And the discovery scanner runs in mock mode
    When an admin sends POST /api/v1/sites/{id}/discovery/scan
    Then the server responds with 202

  Scenario: Real scan rejected when a declared tunnel gateway is stale (BR-034)
    Given the discovery scanner runs in real mode
    And a site declares a gateway peer whose last handshake is older than 3 minutes
    When an admin sends POST /api/v1/sites/{id}/discovery/scan
    Then the server responds with 409

  Scenario: Scan of a site's CIDR finds live hosts not yet registered (F-21, BR-035)
    Given a site with a connected gateway peer and a recent handshake
    And the discovery scanner runs in mock mode
    When an admin starts a scan and polls until it is done
    Then the job state is "done"
    And the returned hosts each carry openPorts and an editable typeGuess
    And every returned host has alreadyRegistered false

  Scenario: Import is idempotent on (site, ip) (BR-036)
    Given a site with no resources
    When an admin imports a host "10.91.0.5" as type "camera"
    Then the response reports imported 1 and skipped 0
    And a resource with ip "10.91.0.5" exists in the site
    When the admin imports the same host again
    Then the response reports imported 0 and skipped 1

  Scenario: Import rejects a type outside the allowlist (BR-035)
    Given a site with a connected gateway
    When an admin imports a host with type "unknown"
    Then the server responds with 400
    And no resource is created
```
