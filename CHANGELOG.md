# Changelog

One line per change, newest first. Binaries, checksums and the raw commit list are on the
[GitHub releases](https://github.com/chriscohnen/islandr/releases) page; the current release is
summarised in the [README](README.md).

Where a change has a rationale worth reading before you rely on it, the linked ADR carries it.

---

## 1.9.0

- Security: switching off "Allow users to share a port on their own device with a colleague" now also ends the shares that are running. Before, it only prevented new ones: a running share stayed open until it expired, up to a week, and its owner could no longer end it. After the update, shares on a hub where this is switched off are closed as well.
- Added: a site gateway can dial in at an edge hub, not only at the central one: choose the hub when you create the gateway, or move an existing one there. Its key and address stay, and the networks behind it move along; the dialog names them before you save. There is no way back to the central hub.
- Added: the plan an edge hub reads now says who reaches what there, not only which peers it has: role, direct, type and whole-network grants and grants between sites, in the order they are checked, with closed ports first. Its format is version 2 and described at `/api/openapi.yml`; version 1 is no longer served.
- Added: the topology under "My access" shows your own devices, each with "Connected" or "Not connected", at the hub it dials.
- Added: the tunnel can do without IPv4, for single devices or altogether. A device or gateway can have an IPv6 address only, importing one from the WireGuard interface works, and the settings accept an IPv6 subnet alone. The configuration of such a device names only the networks and the DNS server it can reach. A subnet can be removed once no device has its only address in it; Islandr names those that still do ([#86](https://github.com/chriscohnen/islandr/issues/86)).
- Added: Islandr can take the account status from Google Workspace, as it does from Entra ID since 1.6.0. Someone suspended or archived in Google is switched off here too, with their devices, including imported people who have never signed in. Off by default; it uses the service account of the directory import and needs no further permission ([how to](docs/install/identity-google-workspace.md)).
- Changed: the Identity page says how many people the comparison did not find at the provider, so were not checked.
- Fixed: after a switch to another identity provider, the comparison with Entra ID kept running although the Identity page no longer showed it. Closing old Entra accounts could then switch off people here who were still linked to them. It now runs only while Entra ID is the active provider.
- Fixed: changing only the admin address of the Google Workspace import deleted the stored service account. An empty key field now keeps it; "Remove configuration" deletes it.
- Fixed: the preview of the Google Workspace import offered archived accounts as new. When Google refuses, it now shows Google's reason instead of raw JSON.
- Changed: with an IPv6 subnet in the settings, the hub's DNS resolver also listens on the hub's IPv6 address. System → DNS lists every address and says where it does not answer.
- Changed: a network whose gateway dials in at an edge hub always belongs to that hub. The network form shows it instead of asking.
- Changed: when a role, user, network or resource is deleted, the audit log names the memberships and grants that went with it. Before, the entry had only the name of what was deleted, and nothing showed who had lost which access.
- Changed: the edge hub form says what switching one off does: it is not offered for new devices any more, while devices already there stay connected and keep their rules. The dashboard still reports when such an edge falls silent.
- Changed: a backup from the bucket can be restored on a server with another `ISLANDR_ENCRYPTION_KEY`. Stored device keys, the key of the Entra certificate and the Google service account come back readable; before, they needed the old server's key. In the file they are now protected by the backup key alone. Backups made before 1.9.0 can still be restored and still need the old key for these values, so keep it until the last of them has expired. Versions before 1.9.0 refuse the new backups ([ADR-0038](docs/adr/0038-backup-carries-secrets-readable.md), [how to restore](docs/install/backup-s3.md#if-the-server-is-lost)).
- Changed: an `ISLANDR_ENCRYPTION_KEY` added to a hub that had none now protects what is already stored as well, from the next start on: the access to the backup bucket, the backup key, TLS keys and similar secrets. Before, only values saved afterwards were encrypted, although the notice on the backup page disappeared ([how to add one](docs/install.md#adding-an-encryption-key-to-a-hub-that-has-none)).
- Fixed: in container installs, devices did not come back on their own after the WireGuard interface or the host was restarted, unless "Pause firewall writes" had been switched off by hand. They now return within half a minute. That switch never paused anything there, so the settings no longer show it and the dashboard no longer says that firewall writes are paused.
- Fixed: after a restore or import with another encryption key, Islandr now says at once which stored values it cannot read, and what to do. Before, it reported success, and showing such a device's configuration failed later with an error 500. The device itself always kept working.
- Fixed: importing a peer that has both addresses dropped the IPv6 one. Now both come in, and a peer that cannot be imported says why: no address of its own, outside the subnet, or no IPv6 subnet in the settings.
- Fixed: after the tunnel subnet was changed, the DNS resolver kept listening on the hub's old address until Islandr was restarted.
- Fixed: a Let's Encrypt certificate over DNS-01 by hand: the TXT value on the TLS page was replaced once a day and at every restart, so a record you had just added could already be wrong. It now stays until Let's Encrypt gives the order up, which takes about a week. The webhook no longer says "Certificate renewed" while Islandr is still waiting for that record.
- Fixed: while a certificate was missing or due, every start of the hub asked Let's Encrypt twice. With HTTP-01 the first attempt could never succeed, because the hub did not answer requests yet, and it counted towards Let's Encrypt's limits. The hub now asks once, half a minute after the start.
- Fixed: a gateway network that overlaps the hub's IPv6 subnet is refused, as it always was for IPv4.
- Fixed: the device dialog on the Peers page could still offer an edge hub that is switched off, and the list could show an ID instead of its name.
- Fixed: in the topology under "My access", networks behind an edge hub hang from that hub instead of the central one. Topology and map there show only the hubs your own networks hang from.
- Fixed: in the topology and on the map, the green ring around a gateway or edge hub that is online was missing. The same cause left success, warning and error texts in several places without their colour, and the toolbar of a browser RDP session dark on black in the light theme.
- Fixed: explanatory sentences on several pages, the backup page among them, were set in the typewriter font meant for addresses and keys.

## 1.8.0

- Security: withdrawing access now ends open connections, not only new ones. After a grant is removed or expires, or a reservation ends, a running RDP or SSH session through the tunnel stops with its next packet (browser RDP has its own check since 1.7.1); connections that are still granted carry on undisturbed. Changing a resource's address or port also ends sessions to the old one ([ADR-0036](docs/adr/0036-revocation-ends-running-connections.md)).
- Security: on a new native install, the service user's sudo rights for WireGuard cover peer changes only; a small helper checks every argument, and preshared keys no longer touch the disk. Existing hubs keep working unchanged and can [switch in a minute](docs/install.md#narrowing-the-wg-grant) ([ADR-0011](docs/adr/0011-process-privilege-model.md)).
- Security: deleting a user now also disconnects their devices. Before, the firewall closed the way into your networks at once, but the devices themselves stayed connected to the hub until WireGuard was restarted there, and could still reach what the hub itself offers inside the tunnel. Disabling a user always disconnected the devices. If you deleted users in an earlier version, look at the dashboard: devices left behind are counted there as not managed by Islandr. Do not import them; restarting the WireGuard interface or the hub removes them.
- Added: clicking a line in the Atlas shows why that connection exists: the user, the grant behind it (direct, through a role, a type or a whole network), the target and the ports. It also names other grants to the same target and says when one of them already covers the same ports.
- Added: with a user selected, the Atlas shows how many resources and sites that user reaches in total, through how many grants, and whether a whole-network grant is among them.
- Added: the Atlas has a search field that finds a user by name or email and focuses them.
- Added: "Review" in the Atlas lists what deserves a look: resources without a grant, users without a grant, and grants that open a whole network, widest first. Clicking an entry selects it in the diagram.
- Added: Islandr notices when its own firewall rules are changed outside Islandr: a rule added or removed by hand, or the whole table gone. The Firewall page shows it within a minute, with an audit entry and the new webhook event `firewall.drift`. It is reported once and not corrected; "Resync" restores Islandr's rules. Native installations need the [sudoers line](docs/install.md) for reading the ruleset, which new ones already have.
- Added: the dashboard says whether everything is fine or what needs a look: a site gateway that is offline, an edge hub that stopped reporting, a firewall that refused or lost changes, a failed or overdue backup, a certificate with less than 30 days left. Each line leads to where it is fixed. Devices that are simply not connected are not listed. The same list is at `GET /api/v1/dashboard/operations`.
- Added: for certificates over DNS-01 with Cloudflare, a link next to the token field opens Cloudflare's form with the one permission Islandr needs already filled in. You limit the token to your zone and paste it back.
- Added: the DNS-01 check record can live in a zone of its own. A Cloudflare token can change every record in its zone; with a CNAME and the new field "Name for the check record", the token no longer needs your main zone ([how to](docs/install.md#certificate-over-dns-01-with-a-token-that-cannot-touch-your-domain), [ADR-0020](docs/adr/0020-dns01-challenge-with-manual-mode.md)).
- Changed: saving no longer waits for the firewall. A change is stored at once and applied right afterwards; several changes in a row are applied together. The Firewall page shows "Applying …" until it is done, and `applying` in `GET /api/v1/firewall` tells scripts the same ([ADR-0037](docs/adr/0037-firewall-follows-the-commit.md)).
- Changed: when the firewall refuses the latest changes, every admin page says so, not only the Firewall page. Until it is fixed the previous rules stay active, so Islandr tries again every hour and repeats the `firewall.apply_failed` webhook, marked `stillFailing`, while it still fails.
- Changed: on a large screen the ruleset on the Firewall page uses the full height of the window.
- Changed: the peer count in the user list opens the peer list filtered to that user.
- Changed: each row in the user list has one button, "+ Peer", and a "⋯" menu for the rest: view access, admin rights, password, then disable and access until under "Offboarding", and delete at the end. The menu works with mouse, touch and keyboard and stays in view when the table is wider than the screen.
- Changed: disabling a user asks first and says how many devices it switches off. The password is set in a dialog instead of in the row, and removing one is its own button; saving an empty field no longer removes it.
- Changed: tables for peers, users and your own devices show relative times ("5 min ago"), with the exact time on hover. English timestamps use the 24-hour clock. The audit log keeps absolute times.
- Changed: adding a device in "My access" asks only for what most people need; importing your own public key is under "Advanced". "Rotate key" is now "Replace key", and "Check" is now "Test connection".
- Changed: the lists for users, peers and resources and the ACL matrix show placeholder rows while loading.
- Fixed: System → DNS was an empty page in 1.7.0 and 1.7.1. Only the page was affected; name resolution kept working.
- Fixed: deleting a network or changing its address range reaches the firewall at once when a role has access to the whole network. Before, the old range stayed open until the next change elsewhere.
- Fixed: while the firewall was slow to respond, every other save on the hub had to wait for it and could fail.
- Fixed: two changes at exactly the same moment, from two people or a script, could end in an error for one of them. They are now saved one after the other, and a slow answer from Microsoft or Google during a sign-in no longer holds up anybody else.
- Fixed: in container installs the Firewall page said that firewall writes were paused although Islandr was applying them.
- Fixed: dialogs are announced as dialogs by screen readers, close buttons in the ACL matrix have a name, and the device type shows which option has the keyboard focus. In "My access" the focus stays inside an open dialog and returns to where it was afterwards.
- Fixed: a hub that signs in to Entra ID with a certificate no longer shows "Secret: missing", and the certificate in use no longer asks to be uploaded. The chosen sign-in method is marked as chosen.
- Fixed: Microsoft 365 without a client secret, set up with a certificate, was listed as "Not yet configured" while another provider was active, and could not be switched back on there.
- Fixed: the tooltip of the light/dark switch was German in the English interface.
- Removed: the PostgreSQL driver and the `-Psqlite` build flag, for those who build from source ([ADR-0035](docs/adr/0035-sqlite-is-the-only-database.md)). The release binaries never contained the driver.

## 1.7.1

- Security: browser RDP now checks the user, not only the sign-in. A user who had been disabled or deleted, or whose access window had closed, could still open a connection for as long as an earlier sign-in was valid (up to 12 hours). The same check applies to an admin who previews another user's access, and to the user being previewed. Only installations that switched browser RDP on are affected; it is off by default. This gap was reported by Ugur Celik (ucsurf). Thank you.
- Security: a running browser-RDP connection now ends within about 15 seconds when the access behind it does: the user is disabled or expires, the grant or the reservation ends, the sign-in ends (at the latest 12 hours after signing in), browser RDP is switched off, or the resource moves to another address.
- Security: browser RDP now follows two rules the firewall already applied to RDP through the tunnel: a capacity-limited port needs a reservation, and a direct grant ends at its deadline, not up to a minute later.
- Changed: disabling a user, or letting their access expire, also ends their sign-ins. After the account is unlocked they sign in again.
- Fixed: users who reach a resource only through a whole-network grant can now reserve its capacity-limited ports, and the hub's DNS answers them for its name.

## 1.7.0

- Fixed: the masquerade rule for a partner site now names the tunnel network (`10.77.140.0/24`) instead of the hub's own address with the prefix (`10.77.140.1/24`). nftables masked the host bits, so traffic behaved the same; the ruleset text was wrong.
- Security: security keys can only be registered while signed in as the recovery admin (the ENV password); an OIDC admin can still list and remove keys but no longer enrol one. Keys also stop working for sign-in while no `ISLANDR_ADMIN_PASSWORD` is set. Before, a later-disabled admin could keep a way in through a key they had registered.
- Changed: SQLite is now documented as the only supported database ([ADR-0035](docs/adr/0035-sqlite-is-the-only-database.md)). PostgreSQL was never tested and is not supported; nothing changes for existing installations.
- Fixed: two firewall recomputes at the same moment can no longer apply the older ruleset last. They now run one after the other, each until its change is committed.
- Fixed: a resource's "all ports" or range entry no longer opens a port that is held back on the same resource: an unreserved capacity-limited port, or an RDP port set to web-only. The ruleset drops that port ahead of the wider accept; whole-network grants now do the same for web-only ports.
- Added: a resource lists the finished URL of each web port and of each further link, copyable; a partner's public name replaces the IP.
- Added: with a wildcard on a resource, a web port's links can point at `<label>.<name>` (for example `auth.nas`) without an alias of their own; the portal builds the link from the name the hub resolves.
- Changed: System → DNS lists the wildcard (`*.<name>`) of a resource right after its name and after each of its other names, so it is visible which names answer one level below; clicking one fills the test field with an example name.
- Added: "My access" shows a warning on a device without a pre-shared key and lets its owner add one (button "Add pre-shared key"); the configuration with the new key opens right away. Rotating a device's key in "My access", or an admin's "Rotate key", now brings a fresh pre-shared key too. Before, rotating a key from "My access" left the hub with the key pair but without the pre-shared key the device was set up with.
- Added: under Settings, a "Pre-shared keys" card explains what the key protects (also against future attacks on recorded traffic), switches the default for new devices on or off (on) and shows how many active devices still have none.
- Added: the peer list has a search box that finds devices by name, IP address, owner, routed network or public key.
- Added: the peer list marks every active device without a pre-shared key with a warning badge "No pre-shared key".
- Changed: every new device gets its own pre-shared key by default, in the admin dialog (the box is ticked, untick it for a device without) and in the self-service portal. Before, only an admin who ticked the box got one and portal devices never did. Existing devices keep what they have; add a key under Edit → pre-shared key → rotate, then hand the device its new configuration.
- Fixed: a device deleted while the enforcement proxy was down, or whose removal from the WireGuard interface failed, stayed connected to the hub for good. Islandr now remembers the keys it still has to remove and retries until it succeeds. Peers you added to the interface by hand are never touched.
- Changed: the audit log can no longer be cleared from the console or the API. Entries leave it only through a retention setting under Settings (default: keep everything, otherwise at least 30 days); saving a window that removes entries asks first and removes them at once, then a daily run keeps the log within it. The removals and every change of the setting are logged.
- Added: the Firewall page names other firewalls on the hub (ufw, Docker, iptables-nft) whose forward chain drops by default and can therefore still block traffic Islandr allows, and with ufw shows the `ufw route allow` command for each partner range. Islandr only reads for this and never changes those firewalls. A native install needs one more sudoers line, see the install guide. The page stays quiet when that firewall already has a rule that lets the tunnel through (a ufw `route allow` from the WireGuard interface to the uplink).
- Added: the firewall caps the TCP segment size (MSS) of every connection that crosses the WireGuard interface to what the tunnel carries, taken from the interface's MTU. A connection to a partner network or the internet through the hub no longer stalls at the TLS handshake, and the `TCPMSS` lines in `wg0.conf` are no longer needed. Removing them from the file changes nothing in the running kernel; the old rules stay until the next reboot or until you delete them by hand.
- Added: a resource can also answer every name one level below its DNS name (`*.<name>`), so a host behind a reverse proxy that issues one name per app (`keycloak.host.lab.example`) needs no entry per app; an exact name elsewhere still wins, and the setting is off by default
- Fixed: a configuration file or backup is checked before it is imported: an address, address range or protocol that is not what it should be refuses the whole file, and the firewall only ever writes IP addresses and ranges, so a prepared file can no longer put its own text into the rules. Addresses must now be IP literals everywhere, a host name is no longer accepted as a resource address. The API-key scope "config:import" is documented as administrator-equivalent
- Changed: the configuration export without the "Include secrets" box now leaves out every credential, not only private keys: client secrets, password hashes, API keys, webhooks and security keys (a file made with the box ticked is the complete backup, as before). Pre-shared keys have a box of their own, ticked by default, because without them every device\'s configuration stops working after a restore. An export and an import are written to the audit log
- Fixed: importing a configuration file or restoring a backup now applies it. Before, only the database changed: a device the file no longer enabled kept its tunnel, and the firewall kept the old rules until something else recomputed them. Now devices this install knew and the file does not enable are taken off the interface, the enabled ones are pushed and the ruleset is rebuilt; a peer someone added to the interface by hand is left alone
- Fixed: a schedule window could switch a device back on after its user was locked or had expired, and a time-limited self-share stayed in the firewall rules after it ended until the next unrelated change
- Added: the hub can sign in to Microsoft Entra ID with a certificate instead of a client secret. Islandr generates the key pair, only the certificate goes to Microsoft, and the secret keeps working next to it; a renewal runs with two certificates at once, so no sign-in fails, and the Identity page warns 60 days before expiry
- Changed: the Cloudflare notes in the proxy guide name the "Browser Cache TTL" setting, whose default keeps the old front end in the browser for up to four hours after an update
- Changed: the README is half as long — release notes live in this changelog, and edge hubs are listed under the roadmap instead of in a banner
- Changed: the security policy names the supported versions, the reporting routes (GitHub private reporting or mail) and its scope

## 1.6.0

- Added: an account blocked or deleted in Entra ID is switched off here too, with its devices, by an optional comparison with Microsoft Graph on the Identity page (off by default, every 5 to 60 minutes, needs the application permission `User.Read.All`); it changes nothing on an error or when most accounts come back blocked at once, and a person enabled again in Entra stays off until you enable them
- Changed: the VPN subnet is left out of the clients' AllowedIPs when the split-tunnel supernet already covers it
- Added: Settings suggests a split-tunnel supernet for your internal networks, a wide one (the whole private block) and a narrow one, each applied with one click; partner networks outside private space are left out of it
- Added: on a new install Settings suggests a VPN subnet, picked at random from 10.0.0.0/8 so installs differ and clear of common router and VPN ranges, in four sizes up to 16,381 peers; every subnet field now says how many peers it holds
- Added: "My access" has copy buttons for the `ssh` and `sftp` commands next to an SSH or SFTP entry, and Alt+click opens a link by IP address instead of its name (combinable with Shift for no user)
- Added: an SSH port can also offer SFTP, so "My access" shows both links for the one port (SFTP runs over SSH, so the firewall opening stays one)
- Added: a web port (HTTP or HTTPS) can list further links, each a name and a path, so several applications behind one address and port appear in "My access" as separate entries
- Added: an SSH or SFTP port can carry a default user; the link in "My access" then signs in as that account, and Shift+click opens it without a user
- Added: an edge hub shows whether its agent is reporting — online, no current report (older than two minutes) or no report yet — in the edge hub list, the dashboard topology and the world map
- Added: a peer that appears on the WireGuard interface without Islandr knowing it — added by hand with `wg set` or left over — is reported once to the administrator, in the audit log and as the webhook event `wg.unmanaged_peer`
- Added: "My access" tells a user when a device holds a configuration older than the networks it should reach, and offers the new configuration; devices whose configuration was issued before this version are not flagged until it is downloaded again
- Added: enabling a disabled user now lists their switched-off devices and lets you choose which ones come back with them; the default stays that no device is switched on by itself

## 1.5.1

- Fixed: in the dashboard topology, the label of a partner network no longer runs into a device label, and the label of a network or gateway that sits above its hub is written above the box, clear of the link
- Fixed: the Atlas shows every address range of a partner that has several, not only the first

## 1.5.0

- Added: an external network (a partner) can carry several address ranges, up to 16; each is routed to devices, masqueraded through the hub and covered by grants (API: `cidrs` next to `cidr`)
- Added: webhook events `user.created`, `user.updated`, `user.enabled`, `user.disabled` and `user.deleted` (local, OIDC sign-in, Google Workspace import and the external API), for provisioning people into other systems; a plain sign-in sends nothing
- Added: the dashboard DNS tile shows a small graph of the last 30 minutes
- Added: external networks (partners) are drawn in the dashboard topology with a dashed arrow from the hub and the word "Partner", and a chip hides them
- Added: the networks list marks a partner with a corner flag, like the peers table does, and groups the list by kind
- Added: in the Atlas, picking a role shows its network grants (dashed lines and a ring around the network), a network grant can be removed from its line or from the drag dialog, and the grants table has a quick search
- Added: the external API has a plan endpoint for edge hubs (`GET /api/external/v1/edge/{id}/plan`, new scope `plan:read`); edge hubs still need edge software that is not part of Islandr
- Changed: an expanded network in the dashboard topology wraps its resources into columns no taller than the hub's first ring, so the whole diagram stays in view
- Changed: the split-tunnel hint on the DNS page is an informational note, shown only in split-tunnel mode
- Fixed: with the resolver on, a client configuration repeated the hub's address in its DNS line when the DNS field already held it

## 1.4.1

- Fixed: with four or more networks around the hub (for example three gateways and an external network), one or two connected devices dropped off the dashboard topology into its top-left corner, and zoom and reset stopped working
- Changed: in the Atlas, dropping a user on a network's gateway diamond grants the whole network, like dropping on the network itself; without a role selected, a dialog asks for one — pre-filled when the user is in exactly one role — and says how many members the role has

## 1.4.0

- Added: backups to an S3-compatible bucket (AWS, Cloudflare R2, Backblaze B2, MinIO): one encrypted file per backup, with a backup key you generate and write down; a freshly installed instance restores from the bucket's details and that key; Islandr only writes, reads and lists, never deletes ([install guide](docs/install/backup-s3.md))
- Added: automatic backups, daily or weekly at a time you choose; the page shows how the last run went, and a failed scheduled run is written to the audit log and sent as the webhook event `backup.failed`
- Added: the dashboard traffic and hub-load tiles refresh on their own and show a small graph of the last minutes (kept in memory, empty after a restart)
- Added: the Atlas draws every edge hub in a row, each over the networks it serves, and marks external networks with an outer ring and the word "external"; the dashboard topology can be zoomed and dragged
- Added: My access can link a resource by its DNS name instead of its IP (Settings → DNS, off by default, with an override per port); the IP stays one click away. Browser RDP keeps using the IP
- Added: new connections to an external network are logged in the hub's kernel log (`journalctl -k --grep islandr-egress`), at most one per minute and rule
- Added: adding a device with your own public key is marked as the safest option
- Changed: from the resources overview, a click opens the resource in its network, filtered to it, instead of the unfiltered network list; the overview's filter is kept in the address
- Changed: the "all ports" entry of a resource is explained in the port dialog, which warns when it meets a browser-only RDP port
- Fixed: behind a reverse proxy that Islandr listens to on the loopback address (`QUARKUS_HTTP_HOST=127.0.0.1`), every request was answered with `400` since the move to Quarkus 3.40, which refuses any host name but localhost; the public name is accepted again
- Fixed: the first start after the update could log a database lock while applying the firewall; the scheduled-backup check only reads and starts after startup
- Fixed: the refusal to switch edge hubs off while some exist is worded in the console's language
- Added: in the Atlas, dragging a user onto a network grants the whole network to the selected role
- Added: a partner machine in an external network can carry its public name (for example icanhazip.com), which My access can link by; several resources may share it
- Added: admins can switch to the plain user view (My access) and back through the Admin pill; the user-search preview stays available there
- Fixed: the tooltip of a resource in an external network said no gateway was configured; it now says the traffic leaves through the hub's public address
- Fixed: restoring a backup (S3 or the config file) lost everything added since 1.1.0 — an external network came back as an internal one, and DNS names, RDP options, link names, IPv6 addresses, local passwords, avatars, webhooks, edge hubs and most settings were reset. A backup now carries every column of every table, and the tests compare a restored database with the original. Backups from before 1.4.0 still restore, with what they held
- Fixed: the RDP buttons in My access no longer break their labels in a narrow card
- Fixed: hovering the number on a folded grant line in the Atlas shows how many grants it stands for
- Added: a site can be an external network — a partner's public range that only admits fixed source addresses. Devices route that range into the tunnel and the hub sends it on with its own public address; grants decide who may reach it, discovery never scans it. The WAN interface is detected from the default route and can be set under Settings → Network ([install guide](docs/install.md#reaching-a-partner-through-the-hubs-address))
- Fixed: a resource port entry for "all ports" made the firewall refuse the generated ruleset; it is applied again
- Changed: the firewall writes one rule per device, resource and protocol with the ports as a set (`tcp dport { 22, 443 }`) instead of one rule per port; the number of rules shown on the dashboard drops, and rule comments no longer carry the port label
- Changed: Quarkus 3.40 (LTS), up from 3.33; no forced dependency versions remain ([ADR-0032](docs/adr/0032-quarkus-lts-line.md), #88)

## 1.3.0

- Releases, the Docker image and the installed hub (`/usr/share/doc/islandr/`) carry LICENSE, NOTICE and the licences of every bundled library; Settings links to the list. The list is generated from the build and CI rejects a licence outside the allowed set
- Fixed: the edge hubs switch in Settings showed on every tab; it now sits under Network only
- The sign-in screen, the self-service portal and Settings name the copyright holder next to the licence; README and TRADEMARK.md carry the same notice as LICENSE
- Security: sharing a port with a colleague no longer reveals whether an e-mail address has an account; a person who does not exist or may not sign in gets the same answer as one who does
- Security: single sign-on logins carry a `nonce` that the ID token must echo and use PKCE (S256) on the code exchange; a login started before the upgrade has to be started again
- Security: a Content-Security-Policy is sent in report-only mode (violations are logged, nothing is blocked yet) so it can be enforced in a later release
- Security: the session cookie is `Secure` when the browser reached Islandr over HTTPS (directly, or through a proxy named under trusted proxies); security headers on every response (no framing, no content sniffing, same-origin referrer, no camera, microphone or location); `Strict-Transport-Security` only on HTTPS with a certificate a browser can be held to; device names are limited to 64 characters
- Added: `GET /api/external/v1/metrics` — health gauges in the Prometheus text format for existing monitoring, behind a new read-only `monitoring:read` API key scope; a webhook event `firewall.apply_failed` fires when the firewall rules cannot be applied
- Added: a resource can carry a second, IPv6 address; peers, the hub and such resources answer AAAA. Other record types now get an empty answer instead of an A record
- Added: the DNS lookup preview lets you pick the record type (A, AAAA, PTR), shows no-data answers and lists all names of a resource
- Added: the DNS resolver answers reverse lookups (PTR) for tunnel addresses with the same names and visibility as the forward lookup; the lookup preview takes an IP address
- Added: a resource can have more than one DNS name, for a reverse proxy that picks the app by name
- Changed: built and run on Java 25 (LTS); Mandrel 25.0.5.0 for the native binary
- Changed: Quarkus 3.33.4.1 (Netty 4.1.139, Vert.x 4.5.35); native release builds use a pinned Mandrel builder image

## 1.2.1

- Fixed: in the dashboard topology, the labels of devices connected to the hub ran into the hub's own name and into each other. Devices now sit in the gaps between the links to networks, clear of the hub's label, and their name and address point away from the hub

## 1.2.0

Mostly maintenance: a console that is faster to read, a handful of long-standing
rough edges gone, and what is new kept small — figures and history already being
collected, now shown where the question gets asked.

- **The peers list answers its own question** — 14 days of activity as a sparkline per row, how long a connected device has been connected, and sorting by last handshake
- **Its rows are a third as tall** — four labelled action buttons wrapped into three lines below a wide screen. Disable and delete moved into the edit dialog, the device type is now its icon with the word as a tooltip, and the roadwarrior and edge markers became corner flags instead of pills
- **A traffic tile on the dashboard** — bytes in and out over the last hour
- **The topology diagram survives a crowded network** — an expanded resource list draws on its own panel instead of letting the nodes behind it show through, that panel now starts beside the network box rather than on it, and the view moves to whatever you just opened
- **The update check notices a stale `update.sh`** — the copy kept on the hub can be older than the release it is meant to install
- Fixed: an admin viewing another person's access could add a device from there and receive it themselves
- Fixed: a WireGuard subnet too narrow to ever assign a host was accepted at the settings page, instead of failing later at the first peer
- Fixed: warning banners across seven screens named a stylesheet class that does not exist, so none of them had ever carried their amber styling
- Security: hardened how the profile picture is fetched and served at single sign-on
- Security: updated the JSON (Jackson 2.21.7) and telemetry (OpenTelemetry 1.62.0) libraries past their published advisories
- Security: single sign-on links an existing account, or creates one, only for an e-mail address the identity provider marks as verified, and no longer moves an account that is already linked to another sign-in. Microsoft Entra ID is unaffected; a self-run provider has to verify addresses. After switching identity provider, an admin releases each account's old link from the user list, and the next sign-on links it again — see the FAQ ([Single sign-on refuses an unconfirmed e-mail address](docs/faq.md#single-sign-on-refuses-an-unconfirmed-e-mail-address))
- Fixed: on Ubuntu 26.04 the native installer stopped at the sudoers step, because the new default sudo (sudo-rs) refuses the pattern the `nft` lines used. Islandr now stages its ruleset at one fixed path that the installer can name exactly; hubs updated in place keep their sudoers and keep working. A hub upgraded to 26.04 in place stops applying firewall changes until two lines are replaced — `update.sh` warns about it ([install guide](docs/install.md#sudo-rs-on-ubuntu-2604))
- Fixed: on Ubuntu 26.04, creating a peer with a preshared key failed with `fopen: Permission denied`. The key file now lives in `/etc/wireguard/islandr`, the one place `wg` may read it from there. New installs set this up; a hub installed earlier needs two manual steps, which `update.sh` points to ([install guide](docs/install.md#preshared-keys-on-ubuntu-2604), [ADR-0034](docs/adr/0034-preshared-key-files-under-etc-wireguard.md))

**Groundwork: edge hubs.** A second WireGuard hub at a remote site is modelled,
configurable and drawn, but **not usable yet** — it needs software at the edge that
fetches its peers and rules from the hub over the API and enforces the firewall there,
and that does not exist. Until it does, an edge is a database row and a WireGuard
interface maintained by hand. Off until switched on in the network settings; an
installation with one hub sees nothing of it.

- A peer belongs to exactly one hub, named when it is created and not changed afterwards, and its configuration points at that hub — endpoint, server key, routed networks and resolver
- A peer at the central hub can be moved to an edge; the other directions are refused, because the hub cannot revoke a peer at an edge yet
- The central hub leaves an edge's peers alone — not pushed onto its interface by the drift reconciler, not rendered into its ruleset
- The portal asks which location a new device is for, and says where each existing device dials in
- An edge can report connectivity for the peers connected to it and read the preshared keys of the peers it may serve, both scoped to that one edge

## 1.1.0

- **Topology diagram gets three detail tiers for peers** instead of one dot each, plus a wider live-peer window
- **Dashboard gets a peer-traffic ranking table**; a self-service user sees the same figures for their own devices
- **A DNS resolver tile on the dashboard** — local vs. upstream answers over the last 30 minutes, linked to the DNS page
- **A peer can be marked a roadwarrior** — applies the MTU compatibility floor, shown as a flag on My access
- **A self-service user can share one of their own ports** with a colleague — time-limited, revocable, no ACL matrix needed
- **My access can check whether a shared resource is reachable right now**, on demand
- **API keys are scoped instead of admin-equivalent** ([ADR-0026](docs/adr/0026-api-key-scopes.md))
- **`llms.txt` describes the external API** for agent handoff, linked from the API keys page
- **Port scanning detects what's actually listening**, not just the port number
- **Every DNS name is tagged hub/peer/resource**; resolving every resource's name is now an explicit opt-in
- **The users list shows how each person can sign in** — local password, OIDC, or both
- **Theme falls back to local time of day** when nothing else decides it
- Fixed: a user's other sessions weren't revoked on password change; a thrown exception's message now reaches the response body; the DNS lookup preview respects the resolve-all-grants bypass
- **Fixed: a hub could pin a CPU core at 100% for days with the DNS resolver on**, when another process already held TCP port 53 — the resolver kept and reused the broken socket instead of backing off. The status page now says "Active (UDP only)" when this happens
- **Fixed: a slow or lost upstream DNS reply could stall every other query** — a `synchronized` block pinned the virtual thread's one carrier on a single-vCPU hub; replaced with a per-upstream `ReentrantLock`

## 1.0.0

- **Upgrades are boring, and CI proves it on every tag** — `update.sh` backs up binary and database, verifies, watches the restart, and rolls back if it doesn't stay up ([ADR-0033](docs/adr/0033-what-1-0-promises.md))
- **Quarkus moves onto the actual LTS line** (3.29.4 → 3.33.3.2) — the old pin claimed LTS and wasn't, which is how a critical Netty advisory became unfixable ([ADR-0032](docs/adr/0032-quarkus-lts-line.md))
- **Revoking access asks first, and says what it's revoking** — all four revoke buttons in Roles & ACL, not just some of them
- **Destructive actions ask in the console's own voice** instead of the browser's `confirm()` — all twenty-one of them
- **The DNS page's split-tunnel note is one rule, not eight lines of reasoning** — detail moved to [docs/install/dns-clients.md](docs/install/dns-clients.md)
- **Fixed, security: a security-key login could be answered with an enrolment.** No stable release carried this — introduced after 0.23.0, only in 1.0.0 release candidates
- **Every released binary carries build provenance** — `gh attestation verify <file> --repo chriscohnen/islandr`
- **The updater reports a hub with no fail-closed boot ruleset**, which shipped in 0.22.0 and no update can add on its own
- **The heap is capped** so the memory figure is a constant, not a share of the host — 236 MB resident measured on a 1 GB VPS
- **External API: a grant carries its ports as values**, not only as a label — `portDetails` adds id, port, transport, protocol
- **An open port gets a name instead of a number**, resolved from a bundled table, never over the network
- **A resource can be port-scanned on its own**, not only as part of a whole-CIDR sweep
- **A new resource type is a regex-and-GUI change now, not a migration** — **access point** is the first to ship this way
- **The connection heatmap says whose peer it is** — the owning user's avatar sits in front of the name
- **A user can remove their own device from My access** without asking an admin first
- **Security keys have a console**, offered next to the password, never instead of it ([ADR-0028](docs/adr/0028-webauthn-library-and-integration.md), [#67](https://github.com/chriscohnen/islandr/issues/67)); `ISLANDR_WEBAUTHN_RESET=true` is the offline escape hatch
- **A fresh install probes its own WireGuard public key** instead of showing a placeholder until someone notices
- **The sign-in screen has a night sky in dark mode**, the same scene as the website's hero
- **The console says it is open source** — EUPL-1.2 next to the version and in the login footer
- Fixed: a webhook's last delivery status could go stale silently; re-downloading an "encrypted"-retention config showed nothing; "encrypted" retention without a loaded key failed every new device with a bare 500; Settings and My access were unreachable on a phone; the dashboard's "no OIDC provider" hint fired even when a local password already covered it
- **The console looks like the product it belongs to** — constellation empty states, a night sky behind sign-in, hairline hover states throughout, all theme- and `prefers-reduced-motion`-aware

---

## 0.23.0

- **Fixed: a peer stayed "Connected" after it had gone.** The status badge and the "last handshake" column showed the time of the poll rather than the handshake, so Stale and Disconnected were unreachable for any peer that had ever connected ([#87](https://github.com/chriscohnen/islandr/issues/87)).
- **Fixed: the activity heatmap could not report a site outage** — a gateway unreachable for days kept filling its row, so the one case the outage marker exists for never fired.
- **Security keys for the local recovery admin — the endpoints, not yet the console.** Registration, assertion and credential management work over `/api/v1/auth/webauthn`, and an assertion issues the same session a password does; several authenticators can be registered. **There is no screen for it yet** — the console follows in the next release. Note the constraint it inherits from the standard: a credential binds to a name, so a console reached at `https://10.0.0.1` cannot use security keys at all — which is what `hub.<zone>` below exists for ([ADR-0028](docs/adr/0028-webauthn-library-and-integration.md), [#67](https://github.com/chriscohnen/islandr/issues/67)).
- **The resolver answers for the hub itself** — `hub.<zone>` plus an optional alias, so the console is reachable by name without an `/etc/hosts` entry on every device.
- **A self-signed certificate for those names**, for installations with no domain — no public CA can issue for them at all. Settings shows its SHA-256 fingerprint to compare once, rather than leaving a warning to be clicked away.
- **External API: a user or a single peer can be disabled.** Disabling a user takes their peers down with the account.
- **External API: effective grants and the audit log are readable** — who can reach what, and who changed it. Read-only; the audit log's purge has no counterpart there.
- **Fixed: resource cards cut the name short, and their buttons needed a mouse.** Deleting moved into the edit dialog, the full name is available on hover, and the actions no longer appear only on hover — a tablet can use them now.
- **Admins can reach their own self-service portal** — the link existed only for non-admin accounts, though the page always worked.

---

## 0.22.0

- **Fail-closed boot firewall** — a hub whose Islandr does not start now forwards nothing, instead of forwarding the peers in `<iface>.conf` unfiltered. Existing installs need `setup-hub.sh` re-run ([ADR-0031](docs/adr/0031-fail-closed-boot-ruleset.md), [#84](https://github.com/chriscohnen/islandr/issues/84)).
- **Failed local logins carry a progressive delay** — counted per account *and* per source address, never a lockout ([#80](https://github.com/chriscohnen/islandr/issues/80)).
- **A failed login writes a line fail2ban can match**, with the client address and how long the attempt was held; filter and jail in [docs/install/fail2ban.md](docs/install/fail2ban.md).
- **Trusted proxies are a setting** — `X-Forwarded-For` counts only for proxies named under Settings → Reverse proxy, empty by default; `setup-hub.sh` seeds it with `TRUSTED_PROXIES=`.
- **Resource ports can be edited** — a port's thirteen fields were create-only, so correcting one meant deleting the port and every grant on it ([#82](https://github.com/chriscohnen/islandr/issues/82)).
- **A network's DNS server is settable in the scan dialog** and once per gateway on import — without it, a routed network imports as a column of `computer-42` ([#74](https://github.com/chriscohnen/islandr/issues/74)).
- **Avatars can be uploaded** — admins set anyone's, users their own; until now a face arrived only through OIDC or Gravatar ([#85](https://github.com/chriscohnen/islandr/issues/85)).
- **Entra ID setup can be tested** — tenant, client ID, secret and redirect URI are checked separately and the failing one is named; a Secret ID pasted into the Value field is refused before anything is saved.
- Fixed: browser-RDP never saw the automatic "Everyone" role and refused sessions the ruleset allowed ([#83](https://github.com/chriscohnen/islandr/issues/83)); the Microsoft admin-consent return reported a CSRF failure for a consent that had succeeded ([#81](https://github.com/chriscohnen/islandr/issues/81)); the downloaded `.rdp` ignored the port's clipboard setting; IPv6-only peers were offered for an import that could not succeed.

---

## 0.21.0

- **Whole-network grants** — a role can be given a network rather than every host in it. Always full access, no port scoping, and it reaches hosts Islandr has never been told about ([ADR-0029](docs/adr/0029-whole-network-role-grants.md), [#78](https://github.com/chriscohnen/islandr/issues/78)).
- **MAC address and hardware vendor on resources** — resolved from a table inside the binary, so nothing is looked up over the network. Help with naming a scan, not an inventory ([#76](https://github.com/chriscohnen/islandr/issues/76)).
- **Discovery shows hosts while the scan runs**, names which lookup sources it can use for this network, and keeps what it found when stopped ([#75](https://github.com/chriscohnen/islandr/issues/75), [#79](https://github.com/chriscohnen/islandr/issues/79)).
- **Export peers to `<iface>.conf`** — the mirror of "Import from wg0", so removing Islandr does not take its peers with it.
- **Unmanaged peers are on the Dashboard** — peers on the interface Islandr does not manage were visible only to someone who opened the import dialog.
- **Atlas is navigable** — sites selectable, grant kinds readable as text rather than only as an edge colour, grants revocable from the graph.
- **The service starts before the tunnel**, closing the boot-time forwarding gap on a hub where Islandr does come up; the case where it does not is [#84](https://github.com/chriscohnen/islandr/issues/84).
- **WebAuthn: decided, not built** — [ADR-0028](docs/adr/0028-webauthn-library-and-integration.md) settles the approach; no implementation in this release.
- Fixed: a reboot emptied the tunnel — Islandr re-applies its peers at startup and repairs drift while running ([ADR-0030](docs/adr/0030-wireguard-config-file-ownership.md)); an adopted hub could hand out an address a config-file peer already held; a whole-network grant would have reopened capacity-limited ports ([#72](https://github.com/chriscohnen/islandr/issues/72)); the heatmap called healthy gateways outages ([#77](https://github.com/chriscohnen/islandr/issues/77)).

---

## 0.20.0

- **Exclusive ports** — a port can declare how many people may hold it at once: a grant decides who may ask, a reservation who holds it right now ([#72](https://github.com/chriscohnen/islandr/issues/72)).
- **User-level access expiry** — a deadline on the user, checked at login and on every request, cascading to their peers. Closes the bypass where a contractor simply enrolled a fresh device ([#53](https://github.com/chriscohnen/islandr/issues/53)).
- **Security fix: the OIDC login path never checked whether an account was enabled** — a disabled user could sign in through the identity provider.
- **Security fix: sessions outlived the access they were issued for** — disabling a user took effect only at their next login. Every authenticated request re-checks now.
- **Hub load on the Dashboard** — CPU, memory and swap read from `/proc`, preferring a container's cgroup limit over host totals ([#73](https://github.com/chriscohnen/islandr/issues/73)).
- **Discovery names more devices** — mDNS asks the host directly, SSDP/UPnP joins the chain, and link-scope protocols are skipped where they cannot answer.
- **Adopting an existing WireGuard hub got a lot less manual** — bulk select on import, gateways recognised and pre-filled with their networks, a peer's type and owner editable afterwards.
- **`update.sh` can undo a failed update** — binary *and* database backed up before the swap, with `--rollback` on demand.
- **`setup-hub.sh` checks what actually breaks a fresh install** — WireGuard up, enough memory, free ports, firewall rules — and downloads and checksums the binary itself.
- Fixed: the Admin Console called the interface `wg0` whatever it was called; every inline Vue template is now compiled in CI ([ADR-0002](docs/adr/0002-vue-without-npm.md)).

---

## 0.19.0

- **Generic OIDC provider support** — Auth0, Okta or any compliant issuer alongside Microsoft 365 and Google Workspace, discovered via `.well-known` ([#69](https://github.com/chriscohnen/islandr/issues/69)).
- **Outgoing webhooks** — peer, ACL, discovery and certificate events, filtered per webhook, HMAC-SHA256-signed or in Gotify's native format ([#68](https://github.com/chriscohnen/islandr/issues/68)).
- **External API for automation** — a separate `/api/external/v1` surface with API-key auth and a hand-written OpenAPI spec ([ADR-0026](docs/adr/0026-external-api-facade.md), [#15](https://github.com/chriscohnen/islandr/issues/15)).
- **Ad-hoc temporary access grants** — a direct user→resource grant can carry an expiry and is auto-revoked on schedule ([#70](https://github.com/chriscohnen/islandr/issues/70)).
- **Roles & ACL split into a role matrix and direct grants**, with a resource filter for large sites.
- **Security fix: disabling a user now disables their peers too** — before, only the login was blocked and configured tunnels kept working.

---

## 0.18.0

- **Network diagnostics from Atlas** — admin-triggered ping, tracepath and mtr, run unprivileged, with the probed path overlaid on the graph ([ADR-0025](docs/adr/0025-network-diagnostic-helpers.md), [#66](https://github.com/chriscohnen/islandr/issues/66)).
- **Discovery falls back to mDNS and NetBIOS** for hosts a router's DNS never learned a name for ([#48](https://github.com/chriscohnen/islandr/issues/48)).

---

## 0.17.1

- **Security fix: local-password sessions were treated as the bootstrap admin** regardless of the user's actual admin flag ([#55](https://github.com/chriscohnen/islandr/issues/55)).
- Fixed: the DNS resolver ignored direct user→resource grants ([#54](https://github.com/chriscohnen/islandr/issues/54)); the add-grant dialog offered a "no access" option that did nothing ([#57](https://github.com/chriscohnen/islandr/issues/57)); admin key rotation threw a 500 ([#56](https://github.com/chriscohnen/islandr/issues/56)); several layout defects found in live use ([#58](https://github.com/chriscohnen/islandr/issues/58), [#63](https://github.com/chriscohnen/islandr/issues/63)).

---

## 0.17.0

- **Peer-Scheduler** — recurring weekly windows that auto-enable/disable a peer, plus a terminal expiry ([#47](https://github.com/chriscohnen/islandr/issues/47), closes [#10](https://github.com/chriscohnen/islandr/issues/10)).
- **Site-to-site grants** — a site's gateway peer can itself be granted a resource, authorizing the whole CIDR ([#52](https://github.com/chriscohnen/islandr/issues/52)).
- **Atlas view** — a global graph of who can reach what, with click-to-focus and drag-to-grant ([#49](https://github.com/chriscohnen/islandr/issues/49)).
- **Direct user→resource grants** — a one-off exception without going through roles ([ADR-0024](docs/adr/0024-direct-user-resource-grants.md), [#50](https://github.com/chriscohnen/islandr/issues/50)).
- **Keyboard shortcuts** — Escape, `/` and Ctrl/Cmd+S ([#51](https://github.com/chriscohnen/islandr/issues/51)).

---

## 0.16.0

- **Admin-triggered key rotation** — regenerate a peer's keypair in place instead of deleting and recreating it ([#46](https://github.com/chriscohnen/islandr/issues/46)).
- **DNS resolver for resource names** — opt-in, authoritative for the managed zone, ACL-filtered answers ([ADR-0023](docs/adr/0023-resource-dns-resolver-hand-rolled.md)).
- **Tri-state peer connection status** — Connected / Stale / Disconnected, replacing the binary read.
- **The self-service portal gets its own topology, geo-map and heatmap**, scoped to the logged-in user ([#43](https://github.com/chriscohnen/islandr/issues/43)).
- **Reverse-proxy vs. built-in TLS install guide** ([docs/install/reverse-proxy.md](docs/install/reverse-proxy.md)), plus an SQLite backup script.

---

## 0.15.1

- Fixed: config export/import dropped the hub's map location ([#44](https://github.com/chriscohnen/islandr/issues/44)).

---

## 0.15.0

- **Grant access by resource type**, not just by individual resource ([ADR-0022](docs/adr/0022-acl-type-grants.md)).
- **World-map topology view** ([ADR-0021](docs/adr/0021-topology-world-map.md), [#11](https://github.com/chriscohnen/islandr/issues/11)).
- **DNS-01 as an alternative to HTTP-01** — automated against Cloudflare, manual for anyone else ([ADR-0020](docs/adr/0020-dns01-challenge-with-manual-mode.md), [#41](https://github.com/chriscohnen/islandr/issues/41)).
- **CSR generation for the Origin Certificate tab** ([#42](https://github.com/chriscohnen/islandr/issues/42)); the activity heatmap is coloured by traffic volume; a stuck ACME attempt can be cancelled.

---

## 0.14.0

- **Let's Encrypt, fully automatic** — request, install and renew without an external ACME client ([ADR-0019](docs/adr/0019-acme-hand-rolled-client.md), [#30](https://github.com/chriscohnen/islandr/issues/30)).
- **Connection activity heatmap** ([#32](https://github.com/chriscohnen/islandr/issues/32)); device discovery scans by default; the resource list sorts and shows a real "last modified".
- **wg0 bootstrap commands are shown, not run** ([#40](https://github.com/chriscohnen/islandr/issues/40)), and the enforcement banner says what actually broke ([#37](https://github.com/chriscohnen/islandr/issues/37)).
- Fixed: site peers with more than one CIDR did not push ([#38](https://github.com/chriscohnen/islandr/issues/38)); removing a preshared key did not remove it ([#39](https://github.com/chriscohnen/islandr/issues/39)); the forward chain blocked unrelated Docker traffic on a shared host ([#36](https://github.com/chriscohnen/islandr/issues/36)).

---

## 0.13.0

- **HTTPS without a reverse proxy** — Islandr terminates TLS itself ([ADR-0015](docs/adr/0015-builtin-tls-termination.md), [#22](https://github.com/chriscohnen/islandr/issues/22)).
- **MTU guidance instead of a bare number field**, with the portal picking a value for new peers ([#31](https://github.com/chriscohnen/islandr/issues/31)).
- **MTU, keepalive and DNS are editable** without recreating the peer; discovery can scan past a stale handshake; new installs get a working encryption key out of the box.

---

## 0.12.1

- **The UI is fully bilingual** (German default, English), error messages no longer show a raw translation key, and the seeded port groups are English.

---

## 0.12.0

- **Device discovery** — scan a network and turn what answers into resources ([ADR-0014](docs/adr/0014-device-discovery.md), [#20](https://github.com/chriscohnen/islandr/issues/20)).
- **Resource list with bulk actions**; Docker no longer pretends to enforce ([ADR-0012](docs/adr/0012-docker-socket-proxy.md)); config import no longer destroys the instance.

---

## 0.11.0

- **Docker without `NET_ADMIN`** ([ADR-0012](docs/adr/0012-docker-socket-proxy.md), [#13](https://github.com/chriscohnen/islandr/issues/13)).
- **Enforcement mode in Settings**, a default **Everyone** role ([ADR-0013](docs/adr/0013-default-everyone-role.md)), more resource types, and a configurable WireGuard interface.

---

## 0.10.0

- **Browser-based RDP**, **local users with passwords**, a usable bootstrap admin, and password-manager-friendly credential fields.

---

## 0.9.2 – 0.9.4

- Fixes only: the Docker image and native binary boot on a plain `docker run` and on CPU-restricted hosts. Deploy with Docker? Use **0.9.4 or later**.

---

## 0.9.1

- **Path prefix for HTTP/HTTPS resources**, **hub coordinates** in Settings, **Google Workspace user import**, and an on-demand update check.

---

## 0.9.0

- **Protocol quicklaunch in the self-service portal** — RDP, VNC, SSH, SFTP, SMB and IPP via native URI handlers.
- **IPv6 dual-stack peers**, **encrypted private-key retention**, **config export/import**, per-peer MTU override, and a WireGuard client setup guide.
