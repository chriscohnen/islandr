package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.firewall.RulesetService;
import de.chriscohnen.islandr.proxy.EnforcementStatus;
import de.chriscohnen.islandr.proxy.ProxyUnavailableException;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.wg.WgAdapter;
import de.chriscohnen.islandr.wg.WgException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public class PeerService {

    private static final Logger LOG = Logger.getLogger(PeerService.class);

    @PersistenceContext EntityManager em;

    // A device that roams across networks (cellular, hotel Wi-Fi, hotspot)
    // needs the compatibility-floor MTU, not the hub/global default — either
    // because the device type itself typically roams (phone, tablet) or
    // because its owner flagged it as currently traveling (peer-roadwarrior-
    // badge), independent of device type: a roadwarrior laptop needs the same
    // floor a phone always does. Self-service peers never get a custom MTU
    // (that is admin-only via PeerDto.CreateRequest/UpdateRequest.mtu()), so
    // "auto or null" is the whole range for one of these.
    static final java.util.Set<String> MOBILE_DEVICE_TYPES = java.util.Set.of("mobile", "tablet");
    static final int MOBILE_DEFAULT_MTU = 1280;

    static boolean needsCompatMtu(String deviceType, boolean isRoadwarrior) {
        return isRoadwarrior || (deviceType != null && MOBILE_DEVICE_TYPES.contains(deviceType));
    }

    @Inject WgAdapter wg;
    @Inject PendingPeerRemovals pendingRemovals;
    @Inject QrService qr;
    @Inject SettingsService settingsSvc;
    @Inject RulesetService rulesets;
    @Inject EncryptionService encSvc;
    @Inject EnforcementStatus enforcement;

    @ConfigProperty(name = "islandr.wg.interface") String wgInterface;

    /**
     * Whether address allocation consults the live interface for peers Islandr
     * does not manage. Off in the test profile: the mock adapter is one instance
     * for the whole Quarkus instance and keeps entries whose database rows a
     * previous test class deleted, so every test that pins an address would
     * depend on which class ran first. {@code ForeignPeerAddressTest} turns it
     * back on and covers the behaviour deliberately.
     */
    @ConfigProperty(name = "islandr.peers.foreign-address-check-enabled", defaultValue = "true")
    boolean foreignAddressCheckEnabled;

    @Transactional
    public PeerDto.CreateResponse createForUser(String userId, PeerDto.CreateRequest req) {
        if (userId != null) {
            User user = User.findById(userId);
            if (user == null) throw new NotFoundException("user not found: " + userId);
        }
        Settings settings = settingsSvc.get();

        String ip = emptyToNull(req.assignedIp());
        String ip6 = IpSubnet.canonicalAddress(emptyToNull(req.assignedIpv6()));
        requireAnAddress(ip, ip6);
        if (ip != null) validateAssignedIp(ip, settings.wgSubnet, null, null);
        if (ip6 != null) validateAssignedIpv6(ip6, settings.wgSubnet6, null, null);

        String normalisedSiteCidrs = null;
        if (req.isSite()) {
            normalisedSiteCidrs = validateSiteCidrs(req.siteAllowedCidrs(), settings.tunnelSubnets(), null);
        } else if (req.siteAllowedCidrs() != null && !req.siteAllowedCidrs().isBlank()) {
            throw new BadRequestException(
                    "siteAllowedCidrs is only meaningful for type='site' peers — leave it empty for clients");
        }

        String publicKeyToStore;
        String privateKeyForResponse;

        if (!req.hasPublicKey() && !req.hasPrivateKey()) {
            WgAdapter.Keypair kp = wg.genKeypair();
            publicKeyToStore = kp.publicKey();
            privateKeyForResponse = kp.privateKey();
        } else if (req.hasPublicKey() && !req.hasPrivateKey()) {
            publicKeyToStore = req.publicKey();
            privateKeyForResponse = null;
        } else if (req.hasPublicKey() && req.hasPrivateKey()) {
            try {
                String derived = wg.derivePublicKey(req.privateKey());
                if (!derived.equals(req.publicKey())) {
                    throw new BadRequestException(
                            "publicKey does not match the supplied privateKey " +
                            "(derived public key differs). Double-check both fields.");
                }
            } catch (WgException e) {
                LOG.warnf("could not verify pubkey/privkey pairing — accepting blindly: %s", e.getMessage());
            }
            publicKeyToStore = req.publicKey();
            privateKeyForResponse = req.privateKey();
        } else {
            throw new BadRequestException(
                    "privateKey supplied without publicKey. Provide both, or only the publicKey, " +
                    "or neither (to have the server generate a fresh keypair).");
        }

        // A site (gateway) peer is never owned by a User — "Client peers
        // always carry a userId" (Peer.userId's own contract). The internal
        // POST /api/v1/peers route already only ever calls this with
        // userId=null for site peers, but callers reachable from elsewhere
        // (the external facade's single collapsed create endpoint) pass
        // whatever userId came in on the query string — force it to null
        // here too so a site peer can never end up carrying a stray owner
        // no matter which caller skipped that rule upstream.
        String edgeHubId = validateEdgeHubAssignment(emptyToNull(req.edgeHubId()));

        Peer peer = Peer.createNew(req.isSite() ? null : userId, req.name(), publicKeyToStore, ip);
        peer.edgeHubId = edgeHubId;
        peer.assignedIpv6 = ip6;
        peer.type = req.resolvedType();
        peer.siteAllowedCidrs = normalisedSiteCidrs;
        if (peer.isSite()) {
            peer.lat = req.lat();
            peer.lng = req.lng();
            peer.locationLabel = req.locationLabel();
        }
        if (privateKeyForResponse != null) {
            if (settings.isPlaintextRetention()) {
                peer.privateKeyPem = privateKeyForResponse;
            } else if (settings.isEncryptedRetention()) {
                if (!encSvc.isConfigured()) throw encryptionKeyMissing();
                peer.privateKeyPem = encSvc.encrypt(privateKeyForResponse);
            }
        }
        if (req.deviceType() != null && !req.deviceType().isBlank()) {
            peer.deviceType = req.deviceType();
        }
        peer.mtu = (req.mtu() != null && req.mtu() > 0) ? req.mtu() : null;
        String presharedKey = null;
        // psk-default-on: an explicit choice wins, otherwise the setting decides (on by default).
        boolean wantPsk = req.generatePresharedKey() != null
                ? req.generatePresharedKey()
                : settings.pskByDefault;
        if (wantPsk) {
            presharedKey = wg.genPsk();
            peer.presharedKey = presharedKey;
        }
        peer.persist();
        // The unique index on the address is the real guard; validateAssignedIp is only a
        // friendlier early answer and races with a second request. Flush now, so a lost race
        // fails here, before wg set — afterwards the other peer's address would be taken from it
        // on the hub while the database stays healthy (rev-check-create-race).
        try {
            peer.flush();
        } catch (jakarta.persistence.PersistenceException e) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("the address is already assigned to another peer")
                            .build());
        }

        try {
            setOnHub(peer, publicKeyToStore, presharedKey);
        } catch (ProxyUnavailableException e) {
            // Enforcement plane unreachable: keep the peer persisted, mark the gap
            // honestly, and let the reconciler push it once the proxy is back (design §5).
            LOG.warnf("enforcement unavailable during setPeer for peer %s — persisted, not enforced: %s", peer.id, e.getMessage());
            enforcement.markUnavailable(e.getMessage());
        } catch (RuntimeException e) {
            LOG.errorf(e, "wg.setPeer failed for peer %s — transaction will roll back", peer.id);
            throw new WebApplicationException("could not register peer with wg: " + e.getMessage(), 500);
        }

        // Applied once this is committed (ADR-0037). It cannot fail the creation: an apply that
        // does not work shows on the firewall page and is tried again.
        rulesets.requestApply("system:peer_create:" + peer.id);

        String conf = renderConf(privateKeyForResponse, peer.assignedIp, peer.assignedIpv6, presharedKey, settings, peer.mtu, null, peer.includeDns, peer.edgeHubId);
        markConfigIssued(peer, settings);
        String qrPng = privateKeyForResponse != null ? qr.toDataUrl(conf) : null;

        return new PeerDto.CreateResponse(
                PeerDto.Response.from(peer),
                privateKeyForResponse,
                conf,
                qrPng,
                presharedKey);
    }

    /**
     * BR-022: retention says {@code encrypted} but no key is loaded. 503, not
     * 500 — nothing is broken in the code, the instance is missing its key —
     * and the reason goes in the body, so the person at the form reads why
     * instead of a bare status code.
     */
    private static WebApplicationException encryptionKeyMissing() {
        String message = "Private keys are set to be stored encrypted, but no encryption key is loaded. "
                + "An administrator has to load the key (ISLANDR_ENCRYPTION_KEY_PATH or ISLANDR_ENCRYPTION_KEY) "
                + "or pick another key retention mode in the settings.";
        return new WebApplicationException(message,
                Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(message)
                        .type(jakarta.ws.rs.core.MediaType.TEXT_PLAIN).build());
    }

    /** The stored private key, or null when there is none or this hub cannot read it: an edit must not fail over it (BR-055). */
    private String readableKey(Peer peer) {
        if (peer.privateKeyPem == null || !encSvc.isEncrypted(peer.privateKeyPem)) return peer.privateKeyPem;
        try {
            return encSvc.decrypt(peer.privateKeyPem);
        } catch (de.chriscohnen.islandr.crypto.UnreadableSecretException e) {
            return null;
        }
    }

    @Transactional
    public PeerDto.CreateResponse reshow(String peerId) {
        Settings settings = settingsSvc.get();
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        markConfigIssued(peer, settings);
        if (peer.privateKeyPem != null) {
            String rawKey = encSvc.isEncrypted(peer.privateKeyPem)
                    ? encSvc.decrypt(peer.privateKeyPem)
                    : peer.privateKeyPem;
            String conf = renderConf(rawKey, peer.assignedIp, peer.assignedIpv6, peer.presharedKey, settings, peer.mtu, peer.persistentKeepalive, peer.includeDns, peer.edgeHubId);
            String qrPng = qr.toDataUrl(conf);
            return new PeerDto.CreateResponse(
                    PeerDto.Response.from(peer),
                    rawKey,
                    conf,
                    qrPng,
                    peer.presharedKey);
        }
        String confNoKey = renderConf(null, peer.assignedIp, peer.assignedIpv6, peer.presharedKey, settings, peer.mtu, peer.persistentKeepalive, peer.includeDns, peer.edgeHubId);
        return new PeerDto.CreateResponse(
                PeerDto.Response.from(peer),
                null,
                confNoKey,
                null,
                peer.presharedKey);
    }

    /**
     * Suggest the next free IPv4 address inside the configured WireGuard subnet.
     *
     * @throws WebApplicationException 409 if every assignable address is taken.
     */
    /**
     * Addresses held by peers that are on the interface but not in the database.
     * Islandr never writes {@code /etc/wireguard/<iface>.conf}, so a hub adopted
     * from an existing setup carries peers Islandr knows nothing about — and the
     * database alone would hand their address out a second time. WireGuard would
     * then move the address to the new peer, which looks like it worked until the
     * next interface reload gives it back to the foreign peer and traffic for that
     * address reaches the wrong device.
     *
     * <p>Never fatal: if {@code wg} cannot be reached the set is empty and only
     * the database is consulted. An unreachable enforcement plane must not block
     * peer creation.
     *
     * @param v6 true for the IPv6 addresses, false for IPv4
     */
    private java.util.Set<String> foreignAddressesOnInterface(boolean v6) {
        return foreignAddressesOnInterface(v6, null);
    }

    /**
     * @param ignorePublicKey a peer on the interface to leave out — the one
     *        currently being imported. Its address is on the interface and not
     *        yet in the database, which is exactly what "foreign" means here, so
     *        without this the import of an existing peer would reject itself.
     */
    private java.util.Set<String> foreignAddressesOnInterface(boolean v6, String ignorePublicKey) {
        if (!foreignAddressCheckEnabled) return java.util.Set.of();
        java.util.Set<String> known = Peer.<Peer>listAll().stream()
                .map(p -> p.publicKey).collect(java.util.stream.Collectors.toSet());
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            for (WgAdapter.PeerStatus ps : wg.showPeers(wgInterface)) {
                if (known.contains(ps.publicKey())) continue;
                if (ignorePublicKey != null && ignorePublicKey.equals(ps.publicKey())) continue;
                out.addAll(hostAddressesIn(ps.allowedIps(), v6));
            }
        } catch (RuntimeException e) {
            LOG.debugf("could not read live peers for address collision check: %s", e.getMessage());
        }
        return out;
    }

    /**
     * Suggest the next free IPv4 address inside the configured {@code wgSubnet}.
     *
     * @throws WebApplicationException 412 on a hub without an IPv4 subnet, 409 if exhausted.
     */
    public String suggestNextIp() {
        Settings settings = settingsSvc.get();
        if (settings.wgSubnet == null || settings.wgSubnet.isBlank()) {
            throw new WebApplicationException(
                    Response.status(Response.Status.PRECONDITION_FAILED)
                            .entity("this hub has no IPv4 subnet — use next-ip6")
                            .build());
        }
        IpSubnet subnet;
        try {
            subnet = IpSubnet.parse(settings.wgSubnet);
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(
                    "settings.wgSubnet is invalid: " + settings.wgSubnet, 500);
        }
        java.util.Set<String> taken = Peer.<Peer>listAll().stream()
                .map(p -> p.assignedIp)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toCollection(java.util.HashSet::new));
        taken.addAll(foreignAddressesOnInterface(false));
        for (String candidate : subnet.assignableHostIps()) {
            if (!taken.contains(candidate)) return candidate;
        }
        throw new WebApplicationException(
                Response.status(Response.Status.CONFLICT)
                        .entity("no free IP available in subnet " + settings.wgSubnet)
                        .build());
    }

    /**
     * Suggest the next free IPv6 address inside the configured {@code wgSubnet6}.
     *
     * @throws WebApplicationException 412 if wgSubnet6 is not configured, 409 if exhausted.
     */
    public String suggestNextIpv6() {
        Settings settings = settingsSvc.get();
        if (settings.wgSubnet6 == null || settings.wgSubnet6.isBlank()) {
            throw new WebApplicationException(
                    Response.status(Response.Status.PRECONDITION_FAILED)
                            .entity("wgSubnet6 is not configured — set it in Settings first")
                            .build());
        }
        IpSubnet subnet;
        try {
            subnet = IpSubnet.parse(settings.wgSubnet6);
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(
                    "settings.wgSubnet6 is invalid: " + settings.wgSubnet6, 500);
        }
        java.util.Set<String> taken = Peer.<Peer>listAll().stream()
                .filter(p -> p.assignedIpv6 != null)
                .map(p -> IpSubnet.canonicalAddress(p.assignedIpv6))
                .collect(java.util.stream.Collectors.toCollection(java.util.HashSet::new));
        taken.addAll(foreignAddressesOnInterface(true));
        for (String candidate : subnet.assignableHostIps()) {
            if (!taken.contains(candidate)) return candidate;
        }
        throw new WebApplicationException(
                Response.status(Response.Status.CONFLICT)
                        .entity("no free IPv6 available in subnet " + settings.wgSubnet6)
                        .build());
    }

    @Transactional
    public PeerDto.CreateResponse update(String peerId, PeerDto.UpdateRequest req) {
        Settings settings = settingsSvc.get();
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);

        // The hub assignment is decided once, at creation (ADR-I-0003). A
        // request that names a different one is refused with the way out
        // spelled out, because the reason it is refused is not a validation
        // rule but a routing fact: the peer's address lives in one hub's
        // domain, and two hubs holding state about it is the failure this
        // decision exists to prevent. Omitting the field keeps the current
        // value; repeating it unchanged is fine, so the frontend can send the
        // whole peer back.
        String requestedEdge = emptyToNull(req.edgeHubId());
        boolean hubMove = requestedEdge != null && !requestedEdge.equals(peer.edgeHubId);

        String newIp = req.assignedIp() == null ? peer.assignedIp : emptyToNull(req.assignedIp());
        String newIpv6 = IpSubnet.canonicalAddress(emptyToNull(req.assignedIpv6()));
        requireAnAddress(newIp, newIpv6);
        boolean ipChanged = !java.util.Objects.equals(peer.assignedIp, newIp);
        if (ipChanged && newIp != null) {
            validateAssignedIp(newIp, settings.wgSubnet, peer.id, null);
        }

        boolean ip6Changed = !java.util.Objects.equals(IpSubnet.canonicalAddress(peer.assignedIpv6), newIpv6);
        if (ip6Changed && newIpv6 != null) {
            validateAssignedIpv6(newIpv6, settings.wgSubnet6, peer.id, null);
        }

        // Type switch (null = leave alone). Applied before the CIDR validation
        // below so the new type decides which branch runs.
        boolean typeChanged = req.type() != null && !req.type().isBlank() && !req.type().equals(peer.type);
        if (typeChanged) {
            if (!"client".equals(req.type()) && !"site".equals(req.type())) {
                throw new BadRequestException("type must be 'client' or 'site'");
            }
            if ("site".equals(req.type())) {
                // A site gateway is owned by the network, not by a user, and a
                // device category is meaningless for it.
                peer.userId = null;
                peer.deviceType = null;
            }
            peer.type = req.type();
        }

        // Owner reassignment (null = leave alone, "" = unassign, id = assign).
        // Runs after the type switch so "site" has already cleared the owner and
        // the contradiction below is judged against the peer's final type.
        boolean userChanged = false;
        if (req.userId() != null) {
            String newUserId = req.userId().isBlank() ? null : req.userId();
            if (newUserId != null) {
                if (peer.isSite()) {
                    throw new BadRequestException(
                            "userId is only meaningful for type='client' peers — a site gateway is owned by the network");
                }
                if (User.<User>findById(newUserId) == null) {
                    throw new NotFoundException("user not found: " + newUserId);
                }
            }
            userChanged = !java.util.Objects.equals(peer.userId, newUserId);
            peer.userId = newUserId;
        }

        String normalisedCidrs;
        if (peer.isSite()) {
            normalisedCidrs = validateSiteCidrs(req.siteAllowedCidrs(), settings.tunnelSubnets(), peer.id);
        } else {
            if (req.siteAllowedCidrs() != null && !req.siteAllowedCidrs().isBlank()) {
                throw new BadRequestException("siteAllowedCidrs is only meaningful for type='site' peers");
            }
            normalisedCidrs = null;
        }
        boolean cidrsChanged = !java.util.Objects.equals(peer.siteAllowedCidrs, normalisedCidrs);

        // peer-hub-move-to-edge: central -> edge is allowed and handled here; applyHubMove refuses
        // every other direction with the reason. After the checks above, because it takes the key
        // off the interface: a typing error elsewhere in the form must not cut a site off.
        if (hubMove) applyHubMove(peer, requestedEdge);

        boolean pskChanged = false;
        String pskForWg = null;
        if ("rotate".equals(req.presharedKeyAction())) {
            String newPsk = wg.genPsk();
            peer.presharedKey = newPsk;
            peer.pskRotatedAt = java.time.Instant.now();
            pskForWg = newPsk;
            pskChanged = true;
        } else if ("remove".equals(req.presharedKeyAction())) {
            peer.presharedKey = null;
            pskForWg = "";
            pskChanged = true;
        }

        peer.name = req.name();
        peer.assignedIp = newIp;
        peer.assignedIpv6 = newIpv6;
        peer.siteAllowedCidrs = normalisedCidrs;
        if (req.deviceType() != null && !req.deviceType().isBlank()) {
            peer.deviceType = req.deviceType();
        } else if (req.deviceType() != null) {
            peer.deviceType = null;
        }
        peer.isRoadwarrior = req.isRoadwarrior();
        if (peer.isSite()) {
            peer.lat = req.lat();
            peer.lng = req.lng();
            peer.locationLabel = req.locationLabel();
        } else {
            peer.lat = null;
            peer.lng = null;
            peer.locationLabel = null;
        }
        peer.mtu = (req.mtu() != null && req.mtu() > 0) ? req.mtu() : null;
        // Assigned directly (not `> 0 ? x : null` like mtu): 0 is a meaningful
        // "keepalive off for this peer" override, distinct from null = defer to global.
        peer.persistentKeepalive = req.persistentKeepalive();
        // null (field omitted) keeps the current/default true; only an explicit
        // false turns off the DNS line for this peer.
        peer.includeDns = req.includeDns() == null || req.includeDns();
        peer.validUntil = req.validUntil();
        peer.updatedAt = java.time.Instant.now();
        peer.persist();

        if ((ipChanged || ip6Changed || cidrsChanged || pskChanged || typeChanged) && peer.enabled) {
            try {
                setOnHub(peer, peer.publicKey, pskChanged ? pskForWg : null);
            } catch (ProxyUnavailableException e) {
                LOG.warnf("enforcement unavailable during update setPeer for peer %s — persisted, not enforced: %s", peer.id, e.getMessage());
                enforcement.markUnavailable(e.getMessage());
            } catch (RuntimeException e) {
                LOG.errorf(e, "wg.setPeer failed for updated peer %s", peer.id);
                throw new WebApplicationException(
                        "could not update peer on wg: " + e.getMessage(), 500);
            }
        }

        // A type switch nulls (or frees up) peer.userId, and RuleBuilder derives
        // every grant for a peer from that field — a stale ruleset would keep
        // granting a site gateway the access of the user it used to belong to.
        // A straight reassignment moves the same field and is no different: the
        // peer must lose the old owner's grants and gain the new owner's.
        if (typeChanged || userChanged) {
            rulesets.requestApply((typeChanged ? "system:peer_type_change:" : "system:peer_user_change:") + peer.id);
        }

        String rawKey = readableKey(peer);
        String conf = renderConf(rawKey, peer.assignedIp, peer.assignedIpv6, peer.presharedKey, settings, peer.mtu, peer.persistentKeepalive, peer.includeDns, peer.edgeHubId);
        markConfigIssued(peer, settings);
        String qrPng = rawKey != null ? qr.toDataUrl(conf) : null;
        return new PeerDto.CreateResponse(
                PeerDto.Response.from(peer),
                rawKey,
                conf,
                qrPng,
                peer.presharedKey);
    }

    /**
     * The narrow self-service edit (issue: peer-self-edit; extended by
     * peer-roadwarrior-badge): a device's name, category and roadwarrior
     * flag, nothing else. Unlike {@link #update}, this never touches IP,
     * CIDR, owner or PSK — those are admin concerns reachable only through
     * that method, guarded by {@code Auth.requireAdmin}. None of these fields
     * affect the firewall ruleset, so there is no recompute here.
     */
    @Transactional
    public PeerDto.Response updateSelfDetails(String peerId, String name, String deviceType, boolean isRoadwarrior) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        peer.name = name;
        peer.deviceType = (deviceType == null || deviceType.isBlank()) ? null : deviceType;
        peer.isRoadwarrior = isRoadwarrior;
        // Self-service can never set a custom MTU (that path is admin-only,
        // via PeerDto.UpdateRequest.mtu()), so any value already on the peer
        // is either unset or this same auto compatibility floor — never a
        // deliberately chosen figure (1392, 1420, ...) this must not clobber.
        if (peer.mtu == null || peer.mtu == MOBILE_DEFAULT_MTU) {
            peer.mtu = needsCompatMtu(peer.deviceType, isRoadwarrior) ? MOBILE_DEFAULT_MTU : null;
        }
        peer.updatedAt = java.time.Instant.now();
        return PeerDto.Response.from(peer);
    }

    /**
     * Gives a device a new pre-shared key (or its first one) without touching its
     * key pair. The owner then copies the key into the device's tunnel config,
     * which is why the caller shows it once ({@link #reshow}). When the proxy is
     * down the key is stored and the reconciler pushes it later, as everywhere else.
     */
    @Transactional
    public PeerDto.Response rotatePresharedKey(String peerId) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        String psk = wg.genPsk();
        peer.presharedKey = psk;
        peer.pskRotatedAt = java.time.Instant.now();
        peer.updatedAt = peer.pskRotatedAt;
        peer.persist();
        if (peer.enabled) {
            try {
                setOnHub(peer, peer.publicKey, psk);
            } catch (ProxyUnavailableException e) {
                LOG.warnf("enforcement unavailable during pre-shared key change for peer %s — persisted, not enforced: %s",
                        peer.id, e.getMessage());
                enforcement.markUnavailable(e.getMessage());
            }
        }
        return PeerDto.Response.from(peer);
    }

    @Transactional
    public PeerDto.Response rotatePublicKey(String peerId, String newPublicKey) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        if (newPublicKey == null || newPublicKey.isBlank()) {
            throw new BadRequestException("publicKey is required");
        }
        if (newPublicKey.equals(peer.publicKey)) {
            return PeerDto.Response.from(peer);
        }
        long taken = Peer.count("publicKey = ?1 and id <> ?2", newPublicKey, peerId);
        if (taken > 0) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("publicKey is already used by another peer")
                            .build());
        }
        String oldKey = peer.publicKey;
        peer.publicKey = newPublicKey;
        peer.privateKeyPem = null;
        // A new key pair gets a new pre-shared key with it: the device is being
        // set up again anyway, and the hub must not keep the old one beside a key
        // that never knew it. The device reads it from "My access".
        String newPsk = wg.genPsk();
        peer.presharedKey = newPsk;
        peer.pskRotatedAt = java.time.Instant.now();
        peer.updatedAt = peer.pskRotatedAt;
        peer.persist();

        try {
            wg.removePeer(wgInterface, oldKey);
            if (peer.enabled) {
                setOnHub(peer, peer.publicKey, newPsk);
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "wg key rotation failed for peer %s", peer.id);
            throw new WebApplicationException("could not rotate key on wg: " + e.getMessage(), 500);
        }
        return PeerDto.Response.from(peer);
    }

    /**
     * Generates a fresh keypair server-side and replaces this peer's identity
     * on the hub (issue #46) — an admin-triggered alternative to delete-and-
     * recreate for a suspected-compromised device. Unlike the self-service
     * {@link #rotatePublicKey}, the server generates *both* halves of the
     * keypair (mirroring peer creation) and returns the private key once, so
     * the caller can show a fresh .conf/QR immediately. Respects the
     * configured retention mode exactly like {@link #createForUser} does.
     */
    @Transactional
    public PeerDto.CreateResponse rotateAdminKey(String peerId) {
        Settings settings = settingsSvc.get();
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);

        WgAdapter.Keypair kp = wg.genKeypair();
        String oldKey = peer.publicKey;
        peer.publicKey = kp.publicKey();
        peer.privateKeyPem = null;
        if (settings.isPlaintextRetention()) {
            peer.privateKeyPem = kp.privateKey();
        } else if (settings.isEncryptedRetention()) {
            if (!encSvc.isConfigured()) throw encryptionKeyMissing();
            peer.privateKeyPem = encSvc.encrypt(kp.privateKey());
        }
        peer.keyRotatedAt = java.time.Instant.now();
        // The device is set up from scratch, so it gets a fresh pre-shared key too —
        // also one that had none, which is how an old device without one catches up.
        peer.presharedKey = wg.genPsk();
        peer.pskRotatedAt = peer.keyRotatedAt;
        peer.updatedAt = peer.keyRotatedAt;
        peer.persist();

        try {
            wg.removePeer(wgInterface, oldKey);
            if (peer.enabled) {
                setOnHub(peer, peer.publicKey, peer.presharedKey);
            }
        } catch (ProxyUnavailableException e) {
            // Same graceful-degradation contract as createForUser/update/delete
            // (design §5): the new keypair is already persisted above, so an
            // unreachable proxy must not discard it — this is precisely the
            // incident-response case (issue #46) where the admin needs the
            // fresh .conf/QR regardless of whether the hub can apply it right
            // now; the reconciler pushes it once the proxy is back.
            LOG.warnf("enforcement unavailable during admin key rotation for peer %s — persisted, not enforced: %s", peer.id, e.getMessage());
            enforcement.markUnavailable(e.getMessage());
            // the old key may still be on the interface: owed a removal
            pendingRemovals.record(oldKey);
        } catch (RuntimeException e) {
            LOG.errorf(e, "wg admin key rotation failed for peer %s", peer.id);
            throw new WebApplicationException("could not rotate key on wg: " + e.getMessage(), 500);
        }

        String conf = renderConf(kp.privateKey(), peer.assignedIp, peer.assignedIpv6, peer.presharedKey, settings, peer.mtu, peer.persistentKeepalive, peer.includeDns, peer.edgeHubId);
        markConfigIssued(peer, settings);
        String qrPng = qr.toDataUrl(conf);
        return new PeerDto.CreateResponse(
                PeerDto.Response.from(peer),
                kp.privateKey(),
                conf,
                qrPng,
                peer.presharedKey);
    }

    @Transactional
    public void delete(String peerId) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        try {
            wg.removePeer(wgInterface, peer.publicKey);
        } catch (ProxyUnavailableException e) {
            LOG.warnf("enforcement unavailable during delete removePeer for %s — deleting DB row anyway: %s", peerId, e.getMessage());
            enforcement.markUnavailable(e.getMessage());
            pendingRemovals.record(peer.publicKey);
        } catch (RuntimeException e) {
            LOG.warnf("wg.removePeer failed for %s; deleting DB row anyway: %s", peerId, e.getMessage());
            pendingRemovals.record(peer.publicKey);
        }
        peer.delete();
    }

    /** Admin-initiated enable/disable via the API — marks {@code enabledSource="manual"}
     *  (#47) so PeerScheduleJob won't undo it until the schedule's next transition. */
    @Transactional
    public PeerDto.Response setEnabled(String peerId, boolean enabled) {
        return setEnabled(peerId, enabled, "manual");
    }

    /** Scheduler-initiated enable/disable (#47) — marks {@code enabledSource="schedule"}. */
    @Transactional
    public PeerDto.Response setEnabledBySchedule(String peerId, boolean enabled) {
        return setEnabled(peerId, enabled, "schedule");
    }

    /**
     * Self-service "soft delete" (issue: users-self-delete-peer): the owning
     * user asks, from "My access", for this device to go away. The row stays
     * — only an admin's real {@link #delete} removes it — but the peer stops
     * working immediately, the same {@code wg.removePeer} path {@link
     * #setEnabled} already takes, rather than merely disappearing from the
     * user's own list while quietly staying reachable.
     *
     * <p>Idempotent: asking again just re-stamps the timestamp. The caller
     * (MyPeerResource) is responsible for verifying the peer belongs to the
     * requesting user before calling this — the same split {@link
     * #rotatePublicKey} already uses.
     */
    @Transactional
    public PeerDto.Response requestDeletion(String peerId) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        setEnabled(peerId, false, "manual");
        peer.deletionRequestedAt = java.time.Instant.now();
        return PeerDto.Response.from(peer);
    }

    private PeerDto.Response setEnabled(String peerId, boolean enabled, String source) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        // Re-enabling is how an admin says "keep it" — clears a pending
        // self-service deletion request, or it would sit on an active peer
        // forever with no UI to remove it (found while verifying this
        // feature: re-enabling "the chef" left the badge on regardless).
        // Only reachable for enabled=true from the admin's own toggle;
        // PeerScheduleJob skips a deletion-requested peer entirely, so a
        // schedule can never trigger this branch for one.
        if (enabled) peer.deletionRequestedAt = null;
        if (peer.enabled == enabled) {
            peer.enabledSource = source;
            return PeerDto.Response.from(peer);
        }
        peer.enabled = enabled;
        peer.enabledSource = source;
        peer.updatedAt = java.time.Instant.now();
        if (enabled) {
            setOnHub(peer, peer.publicKey, peer.presharedKey);
        } else {
            wg.removePeer(wgInterface, peer.publicKey);
        }
        return PeerDto.Response.from(peer);
    }

    /**
     * {@code wg set} on this hub's interface — and nothing at all for a peer
     * that dials an edge hub (edge-drift-exclusion, see {@link Peer#ON_THIS_HUB}).
     *
     * <p>Every write to the interface goes through here rather than being
     * guarded at each caller, because the ways a peer reaches the interface
     * are many (create, update, both key rotations, enable) and missing one of
     * them puts a duplicate key on the hub that nothing afterwards removes.
     *
     * <p>Removals are deliberately not guarded: {@code wg set … remove} for a
     * key that is not there is a no-op, and an installation that ran before
     * this exclusion existed may well still carry edge peers on its interface.
     */
    private void setOnHub(Peer peer, String publicKey, String presharedKey) {
        if (peer.edgeHubId != null) return;
        wg.setPeer(wgInterface, publicKey, hubAllowedIpsFor(peer), presharedKey);
    }

    /**
     * Re-push every enabled peer to the WireGuard interface. Used by the proxy
     * reconciler after the enforcement plane comes back (design §6): a full
     * re-apply, not a delta, so the live interface converges to DB state.
     *
     * <p>One peer's rejection (bad stored data, etc.) does not stop the rest of
     * the batch from being pushed — it's logged and skipped instead, so a single
     * broken peer can't silently strand every peer after it in DB order.
     *
     * <p>Propagates {@link ProxyUnavailableException} if the proxy drops
     * mid-reconcile — the reconciler catches it and re-enters the degraded state.
     * That one does abort the batch: if the proxy itself is gone, every
     * remaining call would fail the same way anyway.
     *
     * @return how many peers were pushed successfully (skipped ones excluded)
     */
    /**
     * Re-push only the enabled peers the interface does not currently carry.
     * Called from the activity poller, which already has the live key set from
     * its own {@code showPeers} call — so this costs no extra syscall.
     *
     * <p>The boot repush in {@code WgBootstrap} covers a host reboot, but the
     * same drift happens whenever the interface is reloaded underneath a running
     * Islandr ({@code systemctl restart wg-quick@<iface>}): the peers written by
     * {@code wg set} are gone and nothing would notice until the next edit.
     * Convergence has to be a running property, not a startup event.
     *
     * @param livePublicKeys the keys {@code wg} currently reports
     * @return how many peers were pushed back
     */
    @Transactional
    public int repushMissingPeers(java.util.Set<String> livePublicKeys) {
        int pushed = 0;
        for (Peer peer : Peer.<Peer>list(Peer.ON_THIS_HUB, true)) {
            if (livePublicKeys.contains(peer.publicKey)) continue;
            try {
                setOnHub(peer, peer.publicKey, peer.presharedKey);
                pushed++;
            } catch (ProxyUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                LOG.errorf(e, "drift repush failed for peer %s — skipping, remaining peers still processed", peer.id);
            }
        }
        return pushed;
    }

    @Transactional
    public int repushEnabledPeers() {
        pendingRemovals.retryAll();
        int pushed = 0;
        for (Peer peer : Peer.<Peer>list(Peer.ON_THIS_HUB, true)) {
            try {
                setOnHub(peer, peer.publicKey, peer.presharedKey);
                pushed++;
            } catch (ProxyUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                LOG.errorf(e, "repush failed for peer %s — skipping, remaining peers still processed", peer.id);
            }
        }
        return pushed;
    }

    /**
     * Hub-side AllowedIPs: peer's own /32 (and /128 when dual-stack),
     * plus downstream CIDRs for site peers.
     */
    /**
     * Render every enabled peer as {@code [Peer]} blocks for a server
     * {@code wg0.conf}, ready to be appended to the file by hand.
     *
     * <p>Islandr configures peers with {@code wg set} and never writes
     * {@code /etc/wireguard/<iface>.conf} — the service cannot, its sudo is
     * scoped to {@code nft} and {@code wg} (ADR-0011). That keeps a hub taken
     * over from an existing setup untouched, but it also means the peers
     * Islandr manages disappear when Islandr does. This export is the way out:
     * the admin downloads the blocks and appends them, and the tunnel keeps
     * working without Islandr.
     *
     * <p>Deliberately no {@code [Interface]} section: the interface stays the
     * admin's, exactly as during normal operation. Disabled peers are left out
     * — they are off on purpose, and a file append is not the place to
     * resurrect them.
     */
    public String exportPeersAsWgConf() {
        StringBuilder sb = new StringBuilder();
        sb.append("# WireGuard peers managed by Islandr, exported ")
          .append(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
          .append("\n")
          .append("# Append to /etc/wireguard/").append(wgInterface).append(".conf.\n")
          .append("# No [Interface] section on purpose — that part stays yours.\n")
          .append("# Disabled peers are not included.\n");
        for (Peer peer : Peer.<Peer>list("enabled = true order by name")) {
            sb.append("\n# islandr: ").append(peer.name)
              .append(" (").append(peer.type).append(", peer ").append(peer.id).append(")\n")
              .append("[Peer]\n")
              .append("PublicKey = ").append(peer.publicKey).append("\n");
            if (peer.presharedKey != null && !peer.presharedKey.isBlank()) {
                sb.append("PresharedKey = ").append(peer.presharedKey).append("\n");
            }
            sb.append("AllowedIPs = ").append(hubAllowedIpsFor(peer)).append("\n");
        }
        return sb.toString();
    }

    /** A peer's own addresses as host routes, only those it has (BR-048): {@code 10.8.0.5/32,fd11::5/128}. */
    private static String hostCidrs(String ip, String ip6) {
        return java.util.stream.Stream.of(ip == null ? "" : ip + "/32", ip6 == null || ip6.isBlank() ? "" : ip6 + "/128")
                .filter(s -> !s.isEmpty()).collect(java.util.stream.Collectors.joining(","));
    }

    private static String hubAllowedIpsFor(Peer peer) {
        StringBuilder sb = new StringBuilder(hostCidrs(peer.assignedIp, peer.assignedIpv6));
        if (peer.isSite() && peer.siteAllowedCidrs != null && !peer.siteAllowedCidrs.isBlank()) {
            // siteAllowedCidrs is stored "cidr1, cidr2, ..." (comma+space) for
            // human-readable display (validateSiteCidrs joins with ", "). The
            // wire value the proxy parses has no tolerance for whitespace
            // (net.ParseCIDR rejects a leading space), so strip it here rather
            // than loosen the proxy's intentionally strict parser.
            sb.append(",").append(peer.siteAllowedCidrs.replace(" ", ""));
        }
        return sb.toString();
    }

/**
     * The hub a new peer will dial in at (ADR-I-0003), or null for the central
     * hub. Refuses an unknown edge and one that cannot serve anybody yet.
     *
     * <p>Both refusals are 400 rather than silent corrections on purpose: an
     * admin who names an edge means it, and storing something else — or
     * nothing — would leave a peer whose configuration points at one hub and
     * whose row says another.
     */
    private String validateEdgeHubAssignment(String edgeHubId) {
        if (edgeHubId == null) return null;
        de.chriscohnen.islandr.acl.EdgeHub edge = de.chriscohnen.islandr.acl.EdgeHub.findById(edgeHubId);
        if (edge == null) {
            throw new BadRequestException("edge hub not found: " + edgeHubId);
        }
        // An edge without an endpoint and a server key cannot serve anyone:
        // the peer's configuration has nowhere to dial and no key to trust.
        // Refused here rather than when the .conf is rendered, so the error
        // lands on the decision that caused it (edge-endpoint-fields).
        if (!edge.canServePeers()) {
            throw new BadRequestException(
                    "edge hub '" + edge.name + "' has no endpoint and server public key yet — set "
                    + "those on the edge hub first, otherwise this peer's configuration cannot be "
                    + "rendered.");
        }
        return edgeHubId;
    }

    /**
     * peer-hub-move-to-edge: move a peer from the central hub to an edge.
     *
     * <p>ADR-I-0003 made the assignment immutable because a move shifts an
     * address between two routing domains while both sides still hold state
     * about it. That holds in general and not in this one direction: the side
     * being left is the hub's own interface, so the hub can take the key off
     * it. Afterwards no key works at two hubs, which is the invariant the
     * decision is actually protecting.
     *
     * <p>Every other direction stays refused, and not because of routing:
     * until an edge fetches its configuration from the hub
     * ({@code edge-plan-peers}), the hub cannot revoke anything there. A move
     * away from an edge would leave a working tunnel behind while the UI
     * reported success.
     *
     * <p>The key pair is not rotated. There is no stale trust to cut, the peer
     * may have imported its own key, and what actually changes — the entire
     * {@code [Peer]} block — comes out of the next config download.
     *
     * <p>A gateway takes its networks along (BR-045), in the same transaction:
     * the central hub has no tunnel to them any more.
     */
    @Transactional
    public PeerDto.Response moveToHub(String peerId, String targetEdgeHubId) {
        Peer peer = Peer.findById(peerId);
        if (peer == null) throw new NotFoundException("peer not found: " + peerId);
        String target = emptyToNull(targetEdgeHubId);

        // Order matters for the message: a peer at an edge gets the reason it
        // cannot move at all, whatever the target. "Already central" is only
        // the right answer for a peer that is in fact already central.
        if (peer.edgeHubId == null && target == null) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("this peer already dials the central hub")
                            .build());
        }
        applyHubMove(peer, target);
        peer.updatedAt = java.time.Instant.now();
        peer.persist();
        return PeerDto.Response.from(peer);
    }

    /** The guarded half of {@link #moveToHub}, so the edit form can perform the
     *  same move without a second endpoint and a second set of rules. */
    private void applyHubMove(Peer peer, String targetEdgeHubId) {
        if (peer.edgeHubId != null) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("this peer dials edge hub " + peer.edgeHubId + ", and the hub "
                                    + "cannot revoke a peer at an edge yet — moving it would leave a "
                                    + "working tunnel there while this console reported success. "
                                    + "Delete the peer, remove it at the edge, and create a new one.")
                            .build());
        }
        String validated = validateEdgeHubAssignment(targetEdgeHubId);

        // The order matters: take the key off this hub's interface first, so a
        // failure here leaves the peer where it was rather than belonging to an
        // edge while still being trusted centrally.
        try {
            wg.removePeer(wgInterface, peer.publicKey);
        } catch (ProxyUnavailableException e) {
            LOG.warnf("enforcement unavailable during hub move for peer %s — refusing the move: %s",
                    peer.id, e.getMessage());
            throw new WebApplicationException(
                    "the enforcement plane is unreachable, so this peer cannot be taken off the "
                    + "hub's interface — try again once it is back", 503);
        }
        peer.edgeHubId = validated;
        java.time.Instant now = java.time.Instant.now();
        for (Site s : Site.<Site>list("gatewayPeerId", peer.id)) {
            s.edgeHubId = validated;
            s.updatedAt = now;
        }
    }

    private static String validateSiteCidrs(String raw, java.util.List<String> tunnelSubnets, String excludePeerId) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(
                    "siteAllowedCidrs must list at least one CIDR for type='site' peers");
        }
        String[] parts = raw.split(",");
        java.util.List<String> normalised = new java.util.ArrayList<>(parts.length);
        java.util.List<IpSubnet> parsed = new java.util.ArrayList<>(parts.length);
        for (String part : parts) {
            String cidr = part.trim();
            if (cidr.isEmpty()) continue;
            IpSubnet s;
            try {
                s = IpSubnet.parse(cidr);
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("invalid CIDR in siteAllowedCidrs: " + cidr);
            }
            for (String tunnel : tunnelSubnets) {
                if (s.overlaps(IpSubnet.parse(tunnel))) {
                    throw new BadRequestException(
                            "site CIDR " + cidr + " overlaps the WireGuard subnet " + tunnel +
                            " — pick a network that is not already managed by the tunnel itself");
                }
            }
            normalised.add(cidr);
            parsed.add(s);
        }
        if (normalised.isEmpty()) throw new BadRequestException("siteAllowedCidrs is empty after trimming");
        for (int i = 0; i < parsed.size(); i++) {
            for (int j = i + 1; j < parsed.size(); j++) {
                if (parsed.get(i).overlaps(parsed.get(j))) {
                    throw new BadRequestException(
                            "site CIDRs " + normalised.get(i) + " and " + normalised.get(j) + " overlap each other");
                }
            }
        }
        java.util.List<Peer> siteSiblings = Peer.list("type = ?1", "site");
        for (Peer other : siteSiblings) {
            if (excludePeerId != null && excludePeerId.equals(other.id)) continue;
            if (other.siteAllowedCidrs == null || other.siteAllowedCidrs.isBlank()) continue;
            for (String otherRaw : other.siteAllowedCidrs.split(",")) {
                String otherCidr = otherRaw.trim();
                if (otherCidr.isEmpty()) continue;
                IpSubnet otherSubnet;
                try {
                    otherSubnet = IpSubnet.parse(otherCidr);
                } catch (Exception e) {
                    LOG.warnf("ignoring malformed stored site CIDR on peer %s: %s", other.id, otherCidr);
                    continue;
                }
                for (int i = 0; i < parsed.size(); i++) {
                    if (parsed.get(i).overlaps(otherSubnet)) {
                        throw new BadRequestException(
                                "site CIDR " + normalised.get(i) +
                                " overlaps " + otherCidr +
                                " already declared on peer '" + other.name + "'");
                    }
                }
            }
        }
        return String.join(", ", normalised);
    }

    /** BR-048: a peer without any address would be a key nothing can be routed to or filtered on. */
    private static void requireAnAddress(String ip, String ip6) {
        if (ip == null && ip6 == null) {
            throw new BadRequestException("a peer needs at least one address, IPv4 or IPv6");
        }
    }

    private void validateAssignedIp(String ip, String wgSubnet, String excludePeerId, String importingPublicKey) {
        if (wgSubnet == null || wgSubnet.isBlank()) {
            throw new BadRequestException(
                    "assignedIp was provided but the settings have no IPv4 subnet (wgSubnet)");
        }
        IpSubnet subnet;
        try {
            subnet = IpSubnet.parse(wgSubnet);
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(
                    "settings.wgSubnet is invalid: " + wgSubnet + " — fix it in the Admin Console", 500);
        }
        try {
            if (!subnet.contains(ip)) {
                throw new BadRequestException("assigned IP " + ip + " is outside the wg subnet " + wgSubnet);
            }
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("invalid IP address: " + ip);
        }
        long existing = excludePeerId == null
                ? Peer.count("assignedIp = ?1", ip)
                : Peer.count("assignedIp = ?1 and id <> ?2", ip, excludePeerId);
        if (existing > 0) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("IP " + ip + " is already assigned to another peer")
                            .build());
        }
        if (foreignAddressesOnInterface(false, importingPublicKey).contains(ip)) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("IP " + ip + " is in use by a peer on " + wgInterface
                                    + " that Islandr does not manage — import it first, or pick another address")
                            .build());
        }
    }

    /** @param ip6 in its canonical spelling, see {@link IpSubnet#canonicalAddress} */
    private void validateAssignedIpv6(String ip6, String wgSubnet6, String excludePeerId, String importingPublicKey) {
        if (wgSubnet6 == null || wgSubnet6.isBlank()) {
            throw new BadRequestException(
                    "assignedIpv6 was provided but wgSubnet6 is not configured in Settings");
        }
        IpSubnet subnet;
        try {
            subnet = IpSubnet.parse(wgSubnet6);
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(
                    "settings.wgSubnet6 is invalid: " + wgSubnet6, 500);
        }
        try {
            if (!subnet.contains(ip6)) {
                throw new BadRequestException("assigned IPv6 " + ip6 + " is outside the wg6 subnet " + wgSubnet6);
            }
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("invalid IPv6 address: " + ip6);
        }
        boolean taken = Peer.<Peer>list("assignedIpv6 is not null").stream()
                .anyMatch(p -> !p.id.equals(excludePeerId) && ip6.equals(IpSubnet.canonicalAddress(p.assignedIpv6)));
        if (taken) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("IPv6 " + ip6 + " is already assigned to another peer")
                            .build());
        }
        if (foreignAddressesOnInterface(true, importingPublicKey).contains(ip6)) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("IPv6 " + ip6 + " is in use by a peer on " + wgInterface
                                    + " that Islandr does not manage — import it first, or pick another address")
                            .build());
        }
    }

    /**
     * The client-side {@code AllowedIPs} a configuration carries for a peer at {@code edge}
     * (null = the central hub). One place for the rendering and for the stale-config check,
     * so the two cannot disagree.
     */
    private String computeAllowedIps(Settings settings, boolean peerIncludeDns,
                                     de.chriscohnen.islandr.acl.EdgeHub edge, boolean hasIpv4, boolean hasIpv6) {
        String effectiveDns = edge != null ? edge.dnsServerIp : settings.effectiveClientDns(hasIpv4, hasIpv6);
        // The split-tunnel supernet is dropped for an edge peer and its sites
        // listed individually instead. The supernet is one CIDR declared to
        // cover every site network, so at an edge it would route the other
        // hubs' sites into a tunnel that cannot deliver them — a black hole
        // that looks like a route. Listing this edge's sites is exact.
        String splitSupernet = edge != null ? null : settings.splitSupernet;
        java.util.List<String> siteCidrs = edge != null
                ? de.chriscohnen.islandr.acl.Site.enabledGatewayCidrsServedBy(edge.id)
                : de.chriscohnen.islandr.acl.Site.clientRoutedCidrs();
        return AllowedIpsCalculator.compute(
                settings.tunnelMode, settings.allowedIpsMode, settings.wgClientAllowedIps,
                settings.wgSubnet, settings.wgSubnet6, splitSupernet,
                siteCidrs,
                effectiveDns, peerIncludeDns, hasIpv4);
    }

    /** Order- and spacing-insensitive fingerprint of an {@code AllowedIPs} list. */
    static String allowedIpsFingerprint(String allowedIps) {
        String canonical = java.util.Arrays.stream(allowedIps.split(","))
                .map(String::trim).filter(x -> !x.isEmpty()).sorted()
                .collect(java.util.stream.Collectors.joining(","));
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private de.chriscohnen.islandr.acl.EdgeHub edgeOf(String edgeHubId) {
        return edgeHubId == null ? null : de.chriscohnen.islandr.acl.EdgeHub.findById(edgeHubId);
    }

    /**
     * Notes that a configuration for {@code peer} was produced now, so "Mein Zugang" can tell
     * later when the networks it should carry have moved on. Site gateways are not clients of
     * this configuration and are left out.
     */
    void markConfigIssued(Peer peer, Settings settings) {
        if (!"client".equals(peer.type)) return;
        peer.configAllowedIpsHash = allowedIpsFingerprint(
                computeAllowedIps(settings, peer.includeDns, edgeOf(peer.edgeHubId),
                        peer.assignedIp != null, peer.assignedIpv6 != null));
    }

    /**
     * Which of these peers hold a configuration older than the networks they should reach.
     * One calculation per distinct (hub, DNS, address families) combination, not per device. A peer with no
     * recorded issue is never stale: nothing to compare, and no alarm for every existing device.
     */
    public java.util.Set<String> staleConfigPeerIds(java.util.List<Peer> peers) {
        Settings settings = settingsSvc.get();
        java.util.Map<String, String> wanted = new java.util.HashMap<>();
        java.util.Set<String> stale = new java.util.HashSet<>();
        for (Peer p : peers) {
            if (p.configAllowedIpsHash == null || !"client".equals(p.type)) continue;
            boolean v4 = p.assignedIp != null, v6 = p.assignedIpv6 != null;
            String key = p.edgeHubId + "|" + p.includeDns + "|" + v4 + "|" + v6;
            String now = wanted.computeIfAbsent(key, k -> allowedIpsFingerprint(
                    computeAllowedIps(settings, p.includeDns, edgeOf(p.edgeHubId), v4, v6)));
            if (!now.equals(p.configAllowedIpsHash)) stale.add(p.id);
        }
        return stale;
    }

    /**
     * peer-edge-config-variant (ADR-I-0003): the {@code [Peer]} block names the
     * hub this peer dials, which is its own edge when {@code edgeHubId} is set
     * and the central hub when it is not. Four values differ: the server key,
     * the endpoint, the routed networks, and — the one in {@code [Interface]} —
     * the resolver, which an edge names itself or not at all (edge-peer-dns).
     * The address and MTU are the same wherever a peer dials, because the
     * address pool is shared.
     *
     * @param edgeHubId {@code Peer.edgeHubId} — null for the central hub
     */
    private String renderConf(String privateKey, String assignedIp, String assignedIpv6,
                               String presharedKey, Settings settings, Integer peerMtu,
                               Integer peerKeepalive, boolean peerIncludeDns,
                               String edgeHubId) {
        de.chriscohnen.islandr.acl.EdgeHub edge = null;
        if (edgeHubId != null) {
            edge = de.chriscohnen.islandr.acl.EdgeHub.findById(edgeHubId);
            if (edge == null) {
                // The foreign key and the refusal to delete an edge that still
                // has peers make this unreachable. Said out loud anyway: the
                // silent fallback would hand out a config dialling the central
                // hub with the central hub's key, and it would look correct.
                throw new WebApplicationException(
                        "peer is assigned to edge hub " + edgeHubId + ", which no longer exists"
                        + " — refusing to render a config for the wrong hub", 500);
            }
        }
        String serverPublicKey = edge != null ? edge.serverPublicKey : settings.wgServerPublicKey;
        String serverEndpoint = edge != null ? edge.endpoint : settings.wgServerEndpoint;
        // edge-peer-dns: the central hub's resolver address is routed into a
        // tunnel that ends at the edge, which has neither that resolver nor a
        // route to it — names would fail to resolve while the routing is fine,
        // which reads as "everything is broken". An edge therefore names its
        // own resolver, or none, and never inherits the hub's.
        boolean hasIpv4 = assignedIp != null, hasIpv6 = assignedIpv6 != null;
        String effectiveDns = edge != null ? edge.dnsServerIp : settings.effectiveClientDns(hasIpv4, hasIpv6);

        StringBuilder sb = new StringBuilder();
        sb.append("[Interface]\n");
        if (privateKey != null) {
            sb.append("PrivateKey = ").append(privateKey).append("\n");
        }
        sb.append("Address = ").append(hostCidrs(assignedIp, assignedIpv6)).append("\n");
        if (peerIncludeDns && effectiveDns != null && !effectiveDns.isBlank()) {
            sb.append("DNS = ").append(effectiveDns).append("\n");
        }
        Integer effectiveMtu = peerMtu != null
                ? peerMtu
                : (settings.wgIncludeMtuInConf && settings.wgMtu != null && settings.wgMtu > 0
                    ? settings.wgMtu : null);
        if (effectiveMtu != null) {
            sb.append("MTU = ").append(effectiveMtu).append("\n");
        }

        // The split-tunnel supernet is dropped for an edge peer and its sites
        // listed individually instead. The supernet is one CIDR declared to
        // cover every site network, so at an edge it would route the other
        // hubs' sites into a tunnel that cannot deliver them — a black hole
        // that looks like a route. Listing this edge's sites is exact.
        String allowedIps = computeAllowedIps(settings, peerIncludeDns, edge, hasIpv4, hasIpv6);

        sb.append("\n[Peer]\n");
        sb.append("PublicKey = ").append(serverPublicKey).append("\n");
        if (presharedKey != null && !presharedKey.isBlank()) {
            sb.append("PresharedKey = ").append(presharedKey).append("\n");
        }
        sb.append("AllowedIPs = ").append(allowedIps).append("\n");
        sb.append("Endpoint = ").append(serverEndpoint).append("\n");
        // Effective keepalive: per-peer override wins, else the global default.
        // The value is the switch — omit the line entirely when it resolves to 0.
        int effectiveKeepalive = peerKeepalive != null ? peerKeepalive : settings.wgPersistentKeepalive;
        if (effectiveKeepalive > 0) {
            sb.append("PersistentKeepalive = ").append(effectiveKeepalive).append("\n");
        }

        return sb.toString();
    }

    public java.util.List<PeerDto.WgImportCandidate> wgImportPreview() {
        Settings settings = settingsSvc.get();
        java.util.List<WgAdapter.PeerStatus> live = wg.showPeers(wgInterface);
        java.util.Set<String> existingKeys = Peer.<Peer>listAll()
                .stream().map(p -> p.publicKey).collect(java.util.stream.Collectors.toSet());
        return live.stream().map(ps -> {
            String ip4 = hostAddressesIn(ps.allowedIps(), false).stream().findFirst().orElse(null);
            String ip6 = hostAddressesIn(ps.allowedIps(), true).stream().findFirst().orElse(null);
            boolean exists = existingKeys.contains(ps.publicKey());
            // Listed either way: it is a peer on the interface that Islandr does not manage, which
            // is what this dialog is for. Offered only when the import would accept it.
            String blocked = exists ? null : importBlockedReason(ip4, ip6, settings);
            return new PeerDto.WgImportCandidate(
                    ps.publicKey(),
                    ps.allowedIps(),
                    ip4,
                    ip6,
                    ps.endpoint(),
                    extractRoutedCidrs(ps.allowedIps()),
                    exists,
                    !exists && blocked == null,
                    blocked,
                    ip6 != null && inSubnet(ip6, settings.wgSubnet6),
                    ip4 != null && inSubnet(ip4, settings.wgSubnet));
        }).toList();
    }

    /** Why {@link #wgImport} would refuse a peer with these addresses, null when it would not. */
    private static String importBlockedReason(String ip4, String ip6, Settings settings) {
        if (ip4 == null && ip6 == null) return "no-address";
        // Where the hub has an IPv4 subnet, an IPv4 address outside it is a reason to look at the
        // settings. Where it has none, the peer comes in with its IPv6 address alone.
        if (ip4 != null && settings.hubIp4() != null) return inSubnet(ip4, settings.wgSubnet) ? null : "outside-subnet";
        if (ip6 == null) return "no-ipv4-subnet";
        if (settings.hubIp6() == null) return "no-ipv6-subnet";
        return inSubnet(ip6, settings.wgSubnet6) ? null : "outside-subnet";
    }

    private static boolean inSubnet(String ip, String subnet) {
        if (subnet == null || subnet.isBlank()) return false;
        try {
            return IpSubnet.parse(subnet).contains(ip);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The networks routed behind a peer: every AllowedIP entry that is not the
     * peer's own host address (an IPv4 {@code /32} or an IPv6 {@code /128}).
     * Returns null when there are none — that peer is a plain client.
     *
     * <p>This is the only signal wg gives about whether a peer is a gateway.
     * The hub cannot ask the peer, so the routed prefixes are the evidence.
     */
    static String extractRoutedCidrs(String allowedIps) {
        if (allowedIps == null || allowedIps.isBlank()) return null;
        java.util.List<String> routed = new java.util.ArrayList<>();
        for (String entry : allowedIps.split(",")) {
            String cidr = entry.trim();
            if (cidr.isEmpty() || !cidr.contains("/")) continue;
            String prefix = cidr.substring(cidr.lastIndexOf('/') + 1);
            boolean hostAddress = cidr.contains(":") ? "128".equals(prefix) : "32".equals(prefix);
            if (!hostAddress) routed.add(cidr);
        }
        return routed.isEmpty() ? null : String.join(", ", routed);
    }

    /**
     * Every host address in an AllowedIPs list, in its order: a {@code /32} for IPv4, a
     * {@code /128} for IPv6. Larger prefixes are networks routed behind a
     * gateway peer, not addresses anyone can be assigned, so they are skipped.
     *
     * <p>Taking the *first* address instead would read a gateway's routed
     * subnet — `wg` lists AllowedIPs in config order, which for a site peer
     * commonly starts with the network rather than the tunnel address — and the
     * collision this check exists to prevent would slip through for exactly the
     * peers most likely to be unmanaged on an adopted hub.
     */
    private static java.util.Set<String> hostAddressesIn(String allowedIps, boolean v6) {
        if (allowedIps == null || allowedIps.isBlank()) return java.util.Set.of();
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String entry : allowedIps.split(",")) {
            String e = entry.trim();
            int slash = e.indexOf('/');
            String addr = slash < 0 ? e : e.substring(0, slash);
            String prefix = slash < 0 ? null : e.substring(slash + 1).trim();
            boolean isV6 = addr.contains(":");
            if (isV6 != v6) continue;
            // A bare address (no prefix) is a host address; with one, only the
            // full-length prefix is.
            if (prefix != null && !prefix.equals(v6 ? "128" : "32")) continue;
            if (!v6 && !addr.matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")) continue;
            out.add(IpSubnet.canonicalAddress(addr));
        }
        return out;
    }

    @Transactional
    public java.util.List<PeerDto.WgImportResult> wgImport(java.util.List<PeerDto.WgImportEntry> entries) {
        Settings settings = settingsSvc.get();
        java.util.List<PeerDto.WgImportResult> results = new java.util.ArrayList<>();
        for (PeerDto.WgImportEntry e : entries) {
            if (Peer.find("publicKey", e.publicKey()).count() > 0) {
                results.add(new PeerDto.WgImportResult(e.publicKey(), "skipped", null));
                continue;
            }
            // The peer being imported is on the interface and not yet in the
            // database — the definition of "foreign" for the collision check —
            // so it has to be excluded or every import would reject itself.
            String ip = emptyToNull(e.assignedIp());
            String ip6 = IpSubnet.canonicalAddress(emptyToNull(e.assignedIpv6()));
            requireAnAddress(ip, ip6);
            if (ip != null) validateAssignedIp(ip, settings.wgSubnet, null, e.publicKey());
            if (ip6 != null) validateAssignedIpv6(ip6, settings.wgSubnet6, null, e.publicKey());
            String type = (e.type() == null || e.type().isBlank()) ? "client" : e.type();
            boolean site = "site".equals(type);
            String siteCidrs;
            if (site) {
                siteCidrs = validateSiteCidrs(e.siteAllowedCidrs(), settings.tunnelSubnets(), null);
            } else {
                if (e.siteAllowedCidrs() != null && !e.siteAllowedCidrs().isBlank()) {
                    throw new BadRequestException(
                            "siteAllowedCidrs is only meaningful for type='site' peers — leave it empty for clients");
                }
                siteCidrs = null;
            }
            // Site peers have no owning user (see SitePeerNoUserTest) — drop any
            // userId the caller sent rather than persisting a contradiction.
            Peer p = Peer.createNew(site ? null : e.userId(), e.name(), e.publicKey(), ip);
            p.assignedIpv6 = ip6;
            p.type = type;
            p.siteAllowedCidrs = siteCidrs;
            p.persist();
            LOG.infof("wg-import: created peer %s (%s) ip=%s", p.name, p.id, hostCidrs(ip, ip6));
            results.add(new PeerDto.WgImportResult(e.publicKey(), "imported", p.id));
        }
        return results;
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    /**
     * Per-peer traffic ranking for a UTC-calendar month (peer-traffic-ranking).
     * Shared by the admin endpoint (every peer) and the self-service one
     * (restricted to the caller's own) so a user sees exactly the same
     * figures an admin would for their devices — same query, same rounding,
     * just filtered. {@code restrictToPeerIds == null} means no restriction;
     * an empty set short-circuits to an empty response rather than issuing
     * an {@code in ()} that some JPA providers reject.
     */
    public PeerDto.TrafficRankingResponse trafficRanking(String windowParam, java.util.Set<String> restrictToPeerIds) {
        boolean lastMonth = "last-month".equals(windowParam);
        String window = lastMonth ? "last-month" : "this-month";

        java.time.YearMonth month = lastMonth
                ? java.time.YearMonth.now(java.time.ZoneOffset.UTC).minusMonths(1)
                : java.time.YearMonth.now(java.time.ZoneOffset.UTC);
        String fromDay = month.atDay(1).toString();
        String toDay = month.atEndOfMonth().toString();

        if (restrictToPeerIds != null && restrictToPeerIds.isEmpty()) {
            return new PeerDto.TrafficRankingResponse(window, fromDay, toDay, java.util.List.of());
        }

        String jpql = "select pda.id.peerId, sum(pda.rxBytes), sum(pda.txBytes) "
                + "from PeerDailyActivity pda "
                + "where pda.id.day >= :from and pda.id.day <= :to "
                + (restrictToPeerIds != null ? "and pda.id.peerId in :peerIds " : "")
                + "group by pda.id.peerId";
        var query = em.createQuery(jpql, Object[].class)
                .setParameter("from", fromDay)
                .setParameter("to", toDay);
        if (restrictToPeerIds != null) query.setParameter("peerIds", restrictToPeerIds);

        @SuppressWarnings("unchecked")
        java.util.List<Object[]> sums = query.getResultList();

        if (sums.isEmpty()) {
            return new PeerDto.TrafficRankingResponse(window, fromDay, toDay, java.util.List.of());
        }

        java.util.Map<String, String> userNamesById = User.<User>listAll()
                .stream().collect(java.util.stream.Collectors.toMap(u -> u.id, u -> u.name));

        java.util.List<PeerDto.TrafficRankingRow> rows = new java.util.ArrayList<>();
        for (Object[] row : sums) {
            String peerId = (String) row[0];
            long rx = (Long) row[1];
            long tx = (Long) row[2];
            long total = rx + tx;
            if (total == 0) continue; // nothing consumed this window — not a ranking entry
            Peer p = Peer.findById(peerId);
            if (p == null) continue; // deleted since — its activity rows outlive it
            String userName = p.userId != null ? userNamesById.get(p.userId) : null;
            rows.add(new PeerDto.TrafficRankingRow(p.id, p.name, p.userId, userName, rx, tx, total));
        }
        rows.sort((a, b) -> Long.compare(b.totalBytes(), a.totalBytes()));

        return new PeerDto.TrafficRankingResponse(window, fromDay, toDay, rows);
    }
}
