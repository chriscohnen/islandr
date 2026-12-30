"""Runs inside the container, see run.sh. A hub is backed up to a bucket, lost, and set up again.

The network and the two devices are those of hub_check.py. The bucket is a real S3 server in the same
container, and Islandr's access key may do what docs/install/backup-s3.md allows it: write, read, list.
"The new server" is this container after everything Islandr had on it is gone; the devices are not touched.
"""
import base64, hashlib, hmac, http.server, json, re, secrets, sqlite3, subprocess, threading, time, urllib.error, urllib.request

import hub_check as h
from hub_check import Tab, expect, grant, person, resource, sh, until

BUCKET, S3 = "my-islandr-backups", "http://127.0.0.1:7070"
ROOT, HUB_KEY = ("root", "root-secret"), ("islandr", "islandr-secret")
PASSWORD = "correct horse battery"
DB = "/var/lib/islandr/data/islandr.db"
# What docs/install/backup-s3.md says is left out on purpose.
LEFT_OUT = {"flyway_schema_history", "sessions", "audit_log", "peer_daily_activity", "resource_reservations", "firewall_state",
            "pending_peer_removals", "backup_config"}
LEFT_OUT_COLUMNS = {
    "peers": {"last_seen_at", "last_seen_endpoint", "connected_since", "last_sampled_rx_bytes", "last_sampled_tx_bytes"},
    "settings": {"updated_at", "updated_by", "wg_server_public_key", "wg_server_endpoint", "wan_interface", "trusted_proxies", "client_ip_header"}}


def s3(method, path, who, body=None):
    """The HTTP status of one signed request."""
    r = subprocess.run(["curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "-X", method, "--aws-sigv4", "aws:amz:us-east-1:s3", "--user", ":".join(who),
                        *([] if body is None else ["--data-binary", body]), S3 + path], capture_output=True, text=True)
    return int(r.stdout)


def bucket():
    sh(f"mkdir -p /s3/{BUCKET} /s3-users")
    subprocess.Popen(["versitygw", "--port", "127.0.0.1:7070", "--access", ROOT[0], "--secret", ROOT[1], "--iam-dir", "/s3-users", "posix", "/s3"],
                     stdout=open("/var/log/s3.log", "w"), stderr=subprocess.STDOUT)
    if not until(lambda: s3("GET", "/", ROOT) == 200):
        raise RuntimeError("the S3 server did not start\n" + open("/var/log/s3.log").read())
    sh(f"versitygw admin --access {ROOT[0]} --secret {ROOT[1]} --endpoint-url {S3} create-user --access {HUB_KEY[0]} --secret {HUB_KEY[1]} --role user")
    # The policy from docs/install/backup-s3.md, attached to the bucket instead of the user.
    policy = {"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Principal": {"AWS": [HUB_KEY[0]]}, "Action": ["s3:PutObject", "s3:GetObject"], "Resource": f"arn:aws:s3:::{BUCKET}/islandr-backups/*"},
        {"Effect": "Allow", "Principal": {"AWS": [HUB_KEY[0]]}, "Action": "s3:ListBucket", "Resource": f"arn:aws:s3:::{BUCKET}"}]}
    got = s3("PUT", f"/{BUCKET}?policy=", ROOT, json.dumps(policy))
    if got // 100 != 2:
        raise RuntimeError(f"the bucket refused the policy: {got}\n" + open("/var/log/s3.log").read()[-2000:])


class Receiver:
    """Takes webhook calls and keeps body and headers."""

    def __init__(self):
        self.got = got = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                got.append((self.rfile.read(int(self.headers["content-length"])), dict(self.headers)))
                self.send_response(200)
                self.end_headers()

            def log_message(self, *_):
                pass
        threading.Thread(target=http.server.HTTPServer(("127.0.0.1", 9099), Handler).serve_forever, daemon=True).start()

    def signed_with(self, secret):
        body, headers = self.got[-1]
        return headers.get("X-Islandr-Signature") == "sha256=" + hmac.new(secret.encode(), body, hashlib.sha256).hexdigest() and headers.get("X-Team") == "ops"


def fill(tab, pub):
    """At least one row for everything the API can create without a second party."""
    h.configure(tab, pub, privateKeyRetention="encrypted", peerSelfShareEnabled=True, selfServicePeerCreation=True, wgPersistentKeepalive=0,
                hubLat=52.5, hubLon=13.4, hubLocationLabel="Berlin")
    tab.must("PUT", "/settings/edge-hubs", {"edgeHubsEnabled": True})
    tab.must("PUT", "/settings/portal-links", {"portalLinksUseDnsName": True})
    tab.must("PUT", "/settings/audit-retention", {"days": 365, "confirm": True})
    tab.must("PUT", "/settings/google-workspace", {"serviceAccountJson": '{"type":"service_account"}', "impersonationEmail": "admin@example.com"})

    office = tab.must("POST", "/sites", {"name": "office", "cidr": h.OFFICE, "description": "Head office", "subdomain": "hq"})["id"]
    tab.must("POST", "/sites", {"name": "partner", "cidr": "203.0.113.0/24", "kind": "external", "extraCidrs": ["198.51.100.0/24"]})
    edge = tab.must("POST", "/edge-hubs", {"name": "Santiago", "enabled": True, "lat": -33.4, "lng": -70.6, "endpoint": "edge.example.com:51820", "serverPublicKey": pub})["id"]
    tab.must("POST", "/sites", {"name": "santiago", "cidr": "10.30.0.0/16", "edgeHubId": edge})

    server = resource(tab, office, "server", h.SERVER, 22)
    tab.must("PUT", f"/resources/{server}", {"name": "server", "ip": h.SERVER, "description": "Files", "type": "", "dnsName": "server", "dnsFlat": False, "dnsAliases": ["files"]})
    rdp = {"portEnd": None, "transport": "tcp", "label": "", "pathPrefix": "", "rdpClipboard": True, "rdpFileTransfer": False, "rdpAccessMode": "web-only"}
    tab.must("POST", f"/resources/{server}/ports", {**rdp, "port": 3389, "protocol": "rdp", "maxConcurrentUsers": 1, "maxReservationMinutes": 60, "autoApproveReservations": False})
    web = tab.must("POST", f"/resources/{server}/ports", {**rdp, "rdpClipboard": False, "rdpAccessMode": "native", "port": 443, "protocol": "https", "links": [{"label": "Wiki", "host": "ip", "path": "/wiki"}]})["id"]
    group = tab.must("POST", "/port-groups", {"name": "Mail", "description": "", "members": [{**rdp, "rdpClipboard": False, "rdpAccessMode": "native", "port": 993, "protocol": "imap"}]})["id"]
    other = resource(tab, office, "other", h.lan(0, 51), 22)
    tab.must("POST", f"/resources/{other}/ports/apply-group", {"portGroupId": group})

    alice, bob, carol = person(tab, "alice", True), person(tab, "bob", False), person(tab, "carol", True)
    for p in (alice, bob):
        grant(tab, p["role"], server)
    tab.must("PUT", "/acl/user-grants", {"userId": bob["user"], "resourceId": other, "allPorts": True, "portIds": [], "validUntil": "2099-01-01T00:00:00Z"})
    tab.must("PUT", "/acl/user-grants", {"userId": carol["user"], "resourceId": server, "allPorts": False, "portIds": [web]})
    tab.must("PUT", "/acl/site-grants", {"siteId": office, "resourceId": other, "allPorts": False, "portIds": [tab.must("GET", f"/resources/{other}")["ports"][0]["id"]]})
    tab.must("PUT", "/acl/matrix", {"grants": [{"roleId": carol["role"], "resourceId": server, "allPorts": False, "portIds": [web]}]})
    tab.must("POST", "/acl/network-grants", {"roleId": carol["role"], "siteId": office})
    tab.must("POST", "/acl/type-grants", {"roleId": alice["role"], "siteId": office, "resourceType": "printer"})
    tab.must("PUT", f"/peers/{bob['peer']}/schedule", {"weekdayMask": 127, "activeFrom": "00:00", "activeTo": "23:59"})
    tab.must("PUT", f"/users/{alice['user']}/password", {"password": PASSWORD})
    tab.must("PUT", f"/users/{carol['user']}/valid-until", {"validUntil": "2099-01-01T00:00:00Z"})
    tab.must("PUT", f"/users/{carol['user']}/enabled", {"enabled": False})
    png = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
    tab.http.open(urllib.request.Request(f"{h.BASE}/users/{alice['user']}/avatar", method="PUT", data=png, headers={"content-type": "image/png"}))
    me = signed_in("alice@example.com", PASSWORD)
    me.must("POST", f"/peers/mine/{alice['peer']}/shares", {"targetEmail": "bob@example.com", "port": 8080, "durationMinutes": 10080})

    tab.must("PUT", "/identity/providers/microsoft", {"enabled": True, "clientId": "client", "clientSecret": "secret", "tenantId": "11111111-2222-3333-4444-555555555555"})
    tab.must("POST", "/identity/providers/microsoft/certificate/generate")
    hook = tab.must("POST", "/webhooks", {"url": "http://127.0.0.1:9099/", "description": "Chat", "eventTypes": ["user.created"], "format": "generic",
                                          "headerName": "X-Team", "headerValue": "ops"})["secret"]
    key = tab.must("POST", "/api-keys", {"label": "Monitoring", "scopes": ["peers:read"]})["rawKey"]
    return alice, bob, carol, hook, key


def signed_in(name, password):
    t = Tab()
    t.must("POST", "/auth/login", {"username": name, "password": password})
    return t


def tables():
    """Every table a backup carries, row by row, as the database holds it."""
    db = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    out = {}
    for (name,) in db.execute("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").fetchall():
        if name in LEFT_OUT:
            continue
        rows = db.execute(f'SELECT * FROM "{name}"')  # an encrypted value differs with every key and every time
        cols = [c[0] for c in rows.description]
        keep = [i for i, c in enumerate(cols) if c not in LEFT_OUT_COLUMNS.get(name, ()) and not (name == "settings" and c.startswith(("tls_", "acme_", "pending_")))]
        out[name] = sorted((tuple((cols[i], "encrypted" if str(r[i]).startswith("enc$") else r[i]) for i in keep) for r in rows), key=repr)
    return out


def rules():
    return sorted(l.strip() for l in re.sub(r" counter packets \d+ bytes \d+| # handle \d+", "", h.ruleset()).splitlines())


def call_api(key):
    try:
        with urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:8080/api/external/v1/peers", headers={"authorization": f"Bearer {key}"})) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code


def main():
    pub = h.network()
    bucket()
    calls = Receiver()
    encryption = base64.b64encode(secrets.token_bytes(32)).decode()  # setup-hub.sh makes one per server
    first = h.hub(ISLANDR_ENCRYPTION_KEY=encryption)
    tab = Tab().login()
    alice, bob, carol, hook, api = fill(tab, pub)
    h.settled(tab)
    for who in ("alice", "bob"):
        sh(f"ip netns exec {who} wg-quick up /root/{who}/wg0.conf")
    if not (h.can_connect("alice") and h.can_connect("bob")):
        raise RuntimeError("the devices cannot connect to the first hub")

    print("\nThe backup, with an access key that may write, read and list")
    where = {"endpoint": S3, "region": "us-east-1", "bucket": BUCKET, "accessKey": HUB_KEY[0], "secretKey": HUB_KEY[1]}
    tab.must("PUT", "/admin/backup/config", where)
    paper = tab.must("POST", "/admin/backup/key", {})["key"]
    made = tab.must("POST", "/admin/backup/run")
    expect(made["size"] > 0, "the backup is in the bucket", f"{made['size']} bytes")
    got = s3("DELETE", f"/{BUCKET}/{made['name']}", HUB_KEY)
    expect(got == 403, "the same access key cannot delete it", got)
    other = tab.must("POST", "/admin/backup/key", {"replace": True})["key"]
    before, enforced = tables(), rules()
    print("  --    not filled here, they take a second party:", ", ".join(t for t, rows in sorted(before.items()) if not rows))

    print("\nThe server is lost, a new one gets the same WireGuard key and host name, and an encryption key of its own")
    first.terminate()
    first.wait()
    sh("ip link del wg0; nft flush ruleset; rm -r /var/lib/islandr /opt/islandr /etc/wireguard/islandr /etc/sudoers.d/islandr")
    expect(not h.can_connect("alice") and not h.can_connect("bob"), "no device gets through any more")
    h.tunnel()
    second = h.hub(ISLANDR_ENCRYPTION_KEY=base64.b64encode(secrets.token_bytes(32)).decode())
    tab = Tab().login()
    own = {"wgServerPublicKey": tab.must("GET", "/settings/wg-probe")["publicKey"], "wgServerEndpoint": h.ENDPOINT}
    tab.must("PUT", "/settings", {**tab.must("GET", "/settings"), **own})
    fresh = tables()
    listed = tab.must("POST", "/admin/backup/list", {"conn": where})["backups"]
    expect([b["name"] for b in listed] == [made["name"]], "the new hub finds the backup with the bucket's details")
    tab.call("POST", "/admin/backup/restore", {"conn": where, "name": made["name"], "key": other})
    expect(len(tab.refused) == 1 and tables() == fresh, "another backup key is refused and changes nothing", tab.refused[-1:])

    print("\nRestored, and nothing done on the devices")
    t = time.time()
    counts = tab.must("POST", "/admin/backup/restore", {"conn": where, "name": made["name"], "key": paper})
    for who in ("alice", "bob"):
        expect(until(lambda: h.can_connect(who), 60), f"{who} connects again with the old configuration", f"after {time.time() - t:.0f} s")
    if "unreadable" in counts:
        expect(counts.pop("unreadable") == {}, "it can read everything the old hub kept encrypted")
    else:
        print("  --    this version needs the encryption key of the old hub, so it is started again with that")
        second.terminate()
        second.wait()
        h.hub(ISLANDR_ENCRYPTION_KEY=encryption)
    after = tables()
    different = [name for name in before if before[name] != after.get(name)]
    expect(not different and before.keys() == after.keys(), f"all {len(before)} tables are the same, row by row", different or counts)
    expect(rules() == enforced, "the kernel has the same firewall rules")
    expect(carol["key"] not in sh("wg show wg0 peers"), "the disabled person's device stays off")
    expect(tab.call("GET", "/settings") is None, "nobody is signed in any more")
    tab = Tab().login()
    s = tab.must("GET", "/settings")
    expect({k: s[k] for k in own} == own, "the hub's public key and host name are the ones entered on the new server")
    expect((tab.call("GET", f"/peers/{alice['peer']}/conf") or {}).get("conf") == alice["conf"], "it shows alice's stored configuration again, letter for letter")
    expect(signed_in("alice@example.com", PASSWORD), "alice signs in with her password")
    expect((call_api(api), call_api(api + "x")) == (200, 401), "the API key works")
    calls.got.clear()
    tab.must("POST", "/users", {"name": "dora", "email": "dora@example.com"})
    expect(until(lambda: calls.got, 10) and calls.signed_with(hook), "the webhook is delivered with the old secret and header")


if __name__ == "__main__":
    h.run(main)
