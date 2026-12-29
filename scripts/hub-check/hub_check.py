"""Runs inside the container, see run.sh. One hub, two people with a device each, one SSH server.

    alice (netns) ──wg──┐
                        hub (this netns: wg0, nftables, Islandr) ── server (netns, sshd)
    bob   (netns) ──wg──┘
"""
import collections, http.cookiejar, http.server, json, os, re, shutil, subprocess, threading, time
import urllib.error, urllib.request

BASE = "http://127.0.0.1:8080/api/v1"
SERVER, LOG = "10.20.0.50", "/var/log/islandr.log"
TABS, ROUNDS, BURST = 4, 25, 80
failures = []


def sh(cmd, check=True, **kw):
    r = subprocess.run(cmd, shell=True, text=True, capture_output=True, **kw)
    if check and r.returncode:
        raise RuntimeError(f"{cmd}\n{r.stdout}{r.stderr}")
    return r.stdout


def expect(ok, text, detail=""):
    print(("  ok    " if ok else "  FAIL  ") + text + (f"  [{detail}]" if detail != "" else ""), flush=True)
    if not ok:
        failures.append(text)


def until(cond, seconds=20, every=0.1):
    end = time.time() + seconds
    while time.time() < end:
        if cond():
            return True
        time.sleep(every)
    return False


class Tab:
    """One signed-in browser tab."""

    def __init__(self):
        self.http = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.statuses, self.times, self.refused = collections.Counter(), [], []

    def call(self, method, path, body=None):
        req = urllib.request.Request(BASE + path, method=method, headers={"content-type": "application/json"},
                                     data=None if body is None else json.dumps(body).encode())
        t = time.time()
        try:
            with self.http.open(req, timeout=60) as r:
                status, raw = r.status, r.read()
        except urllib.error.HTTPError as e:
            status, raw = e.code, e.read()
        if method != "GET":
            self.statuses[status] += 1
            self.times.append(time.time() - t)
            if status >= 300:
                self.refused.append(f"{method} {path.split('/')[1]} {status} {raw[:120]!r}")
        return json.loads(raw) if raw[:1] in (b"{", b"[") else None

    def must(self, method, path, body=None):
        before = len(self.refused)
        out = self.call(method, path, body)
        if len(self.refused) > before:
            raise RuntimeError(self.refused[-1])
        return out

    def login(self):
        self.must("POST", "/auth/login", {"username": "admin", "password": "hub-check"})
        return self


class Ssh:
    """An SSH session that stays open. `busy` prints ten times a second, otherwise it echoes what is typed."""

    def __init__(self, who, busy):
        remote = "while :; do echo tick; sleep 0.1; done" if busy else "cat"
        self.p = subprocess.Popen(["ip", "netns", "exec", who, "ssh", *SSH_OPTS, f"root@{SERVER}", remote],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, bufsize=1)
        self.seen = []
        threading.Thread(target=self._read, daemon=True).start()
        if not busy:
            self.type()
        if not until(lambda: self.seen, 15):
            raise RuntimeError(f"no SSH session for {who}")

    def _read(self):
        for _ in self.p.stdout:
            self.seen.append(time.time())

    def type(self):
        self.p.stdin.write("hello\n")

    def alive(self):
        n = len(self.seen)
        return until(lambda: len(self.seen) > n, 3)

    def answers(self):
        n = len(self.seen)
        self.type()
        return until(lambda: len(self.seen) > n, 3)

    def longest_gap(self, since):
        t = [since] + [x for x in self.seen if x >= since] + [time.time()]
        return max(b - a for a, b in zip(t, t[1:]))


SSH_OPTS = ["-i", "/root/key", "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null", "-o", "ConnectTimeout=4", "-o", "BatchMode=yes"]


def can_connect(who):
    return subprocess.run(["ip", "netns", "exec", who, "ssh", *SSH_OPTS, f"root@{SERVER}", "true"], capture_output=True).returncode == 0


def network():
    sh("sysctl -qw net.ipv4.ip_forward=1; ip link add br0 type bridge; ip addr add 192.0.2.1/24 dev br0; ip link set br0 up")
    for i, who in enumerate(("alice", "bob"), 2):
        sh(f"ip netns add {who}; ip link add u{who} type veth peer name eth0 netns {who}; ip link set u{who} master br0 up;"
           f"ip -n {who} link set lo up; ip -n {who} addr add 192.0.2.{i}/24 dev eth0; ip -n {who} link set eth0 up")
    sh(f"ip netns add server; ip link add lan0 type veth peer name eth0 netns server; ip addr add 10.20.0.1/24 dev lan0; ip link set lan0 up;"
       f"ip -n server link set lo up; ip -n server addr add {SERVER}/24 dev eth0; ip -n server link set eth0 up; ip -n server route add default via 10.20.0.1")
    sh("mkdir -p /run/sshd /root/.ssh; ssh-keygen -q -t ed25519 -N '' -f /root/key; cp /root/key.pub /root/.ssh/authorized_keys; chmod 700 /root/.ssh; ssh-keygen -A")
    sh("ip netns exec server /usr/sbin/sshd")
    sh("umask 077; wg genkey > /root/hub.key; ip link add wg0 type wireguard; wg set wg0 private-key /root/hub.key listen-port 51820;"
       "ip addr add 10.8.0.1/24 dev wg0; ip link set wg0 up")
    return sh("wg pubkey < /root/hub.key").strip()


def hub():
    helper = bool(os.environ.get("ISLANDR_WG_HELPER"))
    sh("install -d -o islandr -g islandr /opt/islandr /var/lib/islandr /var/lib/islandr/data; install -m 0755 /in/islandr /opt/islandr/islandr;"
       "chmod 0711 /etc/wireguard; install -d -m 2750 -o islandr -g root /etc/wireguard/islandr")
    nft, wg = shutil.which("nft"), shutil.which("wg")
    setter = f"{wg} set wg0"
    if helper:
        sh("install -d /usr/local/libexec; install -m 0755 -o root -g root /in/islandr-wg /usr/local/libexec/islandr-wg")
        setter = "/usr/local/libexec/islandr-wg set wg0"
    staged = "/var/lib/islandr/islandr-nft-*.nft"
    grants = [f"{nft} -c -f {staged}", f"{nft} -f {staged}", f"{nft} delete table inet islandr", f"{nft} -j list ruleset",
              f"{nft} list table inet islandr-boot", f"{nft} delete table inet islandr-boot", f"{setter} *", f"{wg} show wg0 dump"]
    with open("/etc/sudoers.d/islandr", "w") as f:
        f.writelines(f"islandr ALL=(root) NOPASSWD: {g}\n" for g in grants)
    sh("chmod 0440 /etc/sudoers.d/islandr; visudo -c -f /etc/sudoers.d/islandr")
    env = {"PATH": os.environ["PATH"], "HOME": "/var/lib/islandr", "ISLANDR_ADMIN_USER": "admin", "ISLANDR_ADMIN_PASSWORD": "hub-check",
           "ISLANDR_WG_INTERFACE": "wg0", "ISLANDR_WG_MODE": "real", "ISLANDR_NFT_MODE": "real", "ISLANDR_USE_SUDO": "true",
           "QUARKUS_DATASOURCE_JDBC_URL": "jdbc:sqlite:/var/lib/islandr/data/islandr.db", "QUARKUS_HTTP_HOST": "127.0.0.1",
           "QUARKUS_HTTP_PORT": "8080", "QUARKUS_HTTP_SSL_PORT": "8443", "ISLANDR_DNS_PORT": "5353",
           "ISLANDR_FIREWALL_DRIFT_CHECK_INTERVAL": "2s"}
    subprocess.Popen(["setpriv", "--reuid=islandr", "--regid=islandr", "--init-groups", "/opt/islandr/islandr", "-Xmx96m"],
                     cwd="/var/lib/islandr", env=env, stdout=open(LOG, "w"), stderr=subprocess.STDOUT)

    def up():
        try:
            urllib.request.urlopen(BASE.replace("/api/v1", "/"), timeout=2)
            return True
        except urllib.error.HTTPError:
            return True
        except OSError:
            return False
    if not until(up, 30):
        raise RuntimeError("Islandr did not start")
    started = lambda: re.search(r"islandr (\S+) native", open(LOG).read())
    until(started, 10)
    print("Islandr", started()[1], "with the wg helper" if helper else "with sudo wg set wg0 *")


def ruleset():
    return sh("nft list table inet islandr")


def allowed(rules):
    return {(m[0], m[1]) for m in re.findall(r"ip saddr (\S+) ip daddr (\S+) .*accept", rules)}


def settled(tab):
    if not until(lambda: not (tab.call("GET", "/firewall") or {}).get("applying"), 60, 0.05):
        raise RuntimeError("the firewall is still applying after 60 s")


def resource(tab, site, name, ip, port):
    r = tab.call("POST", f"/sites/{site}/resources", {"name": name, "ip": ip, "description": "", "type": "", "dnsName": "", "dnsFlat": False})
    if not r or "id" not in r:
        return None
    tab.call("POST", f"/resources/{r['id']}/ports", {"port": port, "portEnd": None, "transport": "tcp", "protocol": "ssh", "label": "", "pathPrefix": "",
                                                    "rdpClipboard": False, "rdpFileTransfer": False, "rdpAccessMode": "native"})
    return r["id"]


def grant(tab, role, res, on=True):
    return tab.call("PUT", "/acl/matrix", {"grants": [{"roleId": role, "resourceId": res, "allPorts": on, "portIds": []}]})


def person(tab, who, psk):
    user = tab.must("POST", "/users", {"name": who, "email": f"{who}@example.com"})["id"]
    role = tab.must("POST", "/roles", {"name": f"role-{who}", "description": ""})["id"]
    tab.must("PUT", f"/roles/{role}/users", {"userIds": [user]})
    ip = tab.must("GET", "/peers/next-ip")["assignedIp"]
    made = tab.must("POST", f"/users/{user}/peers", {"name": f"{who}-laptop", "assignedIp": ip, "assignedIpv6": "", "publicKey": "", "privateKey": "",
                                                    "type": "client", "generatePresharedKey": psk})
    os.makedirs(f"/root/{who}", exist_ok=True)
    with open(f"/root/{who}/wg0.conf", "w") as f:
        f.write(made["conf"])
    os.chmod(f"/root/{who}/wg0.conf", 0o600)
    return {"user": user, "role": role, "ip": ip, "peer": made["peer"]["id"], "key": made["peer"]["publicKey"]}


def quick_saves(tab, site, alice, sessions):
    print(f"\nQuick saves: {TABS} tabs at once, then {BURST} in a row from one, with SSH sessions open")
    start, want, tabs = time.time(), set(), [Tab().login() for _ in range(TABS)]

    def work(k):
        t = tabs[k]
        for i in range(ROUNDS):
            ip = f"10.20.{k + 1}.{i + 1}"
            res = resource(t, site, f"r{k}-{i}", ip, 22)
            if res is None:
                continue
            grant(t, alice["role"], res)
            if i % 2:
                grant(t, alice["role"], res, False)
            else:
                want.add((alice["ip"], ip))
    threads = [threading.Thread(target=work, args=(k,)) for k in range(TABS)]
    [t.start() for t in threads]
    [t.join() for t in threads]
    one = Tab().login()
    last = resource(one, site, "toggled", "10.20.9.9", 22)
    for i in range(BURST):
        grant(one, alice["role"], last, i % 2 == 0)
    tabs.append(one)
    settled(tab)
    n, refused, times = sum(sum(t.statuses.values()) for t in tabs), [r for t in tabs for r in t.refused], sorted(x for t in tabs for x in t.times)
    expect(not refused, f"{n} saves, none refused", f"{len(refused)} refused, e.g. {refused[0]}" if refused else f"median {times[n // 2] * 1000:.0f} ms, slowest {times[-1] * 1000:.0f} ms")
    got = {a for a in allowed(ruleset()) if a[1] != SERVER}
    expect(got == want, "the kernel holds exactly the grants that were saved last", f"{len(got)} rules, missing {len(want - got)}, too many {len(got - want)}")
    log = open(LOG).read()
    expect("SQLITE_BUSY" not in log and "apply failed" not in log, "no database lock and no failed apply in the log",
           f"locks {log.count('[SQLITE_BUSY]')}, failed applies {log.count('apply failed')}")
    for name, s in sessions:
        gap = s.longest_gap(start)
        expect(gap < 2, f"{name}'s SSH session ran through all of it", f"longest pause {gap * 1000:.0f} ms")


def withdrawal(tab, res, alice, bob):
    print("\nWithdrawn access: alice loses the grant, bob keeps his")
    a_busy, a_idle, b_busy, b_idle = Ssh("alice", True), Ssh("alice", False), Ssh("bob", True), Ssh("bob", False)
    t = time.time()
    grant(tab, alice["role"], res, False)
    time.sleep(5)
    after = max(a_busy.seen) - t
    expect(after < 2, "alice's running session stops", f"last output {max(after, 0) * 1000:.0f} ms after saving")
    expect(not a_idle.answers(), "alice's idle session no longer answers")
    expect(not can_connect("alice"), "alice cannot connect again")
    expect(b_busy.longest_gap(t) < 1 and b_busy.alive(), "bob's running session carries on", f"longest pause {b_busy.longest_gap(t) * 1000:.0f} ms")
    expect(b_idle.answers(), "bob's idle session still answers")

    print("\nDisabled user: alice has access again, bob is disabled")
    grant(tab, alice["role"], res)
    settled(tab)
    expect(can_connect("alice"), "alice can connect again after a new grant")
    a_busy = Ssh("alice", True)
    t = time.time()
    tab.must("PUT", f"/users/{bob['user']}/enabled", {"enabled": False})
    time.sleep(5)
    after = max(b_busy.seen) - t
    expect(after < 2, "bob's running session stops", f"last output {max(after, 0) * 1000:.0f} ms after saving")
    expect(bob["key"] not in sh("wg show wg0 peers"), "bob's device is gone from WireGuard")
    expect(a_busy.longest_gap(t) < 1, "alice's session carries on", f"longest pause {a_busy.longest_gap(t) * 1000:.0f} ms")


def changed_by_hand(tab):
    state = lambda: ((tab.call("GET", "/firewall") or {}).get("drift") or {}).get("state")
    print("\nA rule added by hand (checked every 2 s here, every minute on a real hub)")
    if state() is None:
        print("  --    this version does not check for that")
        return
    got = []

    class Hook(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            got.append(self.rfile.read(int(self.headers["content-length"])).decode())
            self.send_response(200)
            self.end_headers()

        def log_message(self, *_):
            pass
    srv = http.server.HTTPServer(("127.0.0.1", 9099), Hook)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    tab.must("POST", "/webhooks", {"url": "http://127.0.0.1:9099/", "description": "", "eventTypes": ["firewall.drift"], "format": "generic"})
    expect(until(lambda: state() == "unchanged"), "\"Unchanged\" after everything above", state())
    sh("nft add rule inet islandr forward ip saddr 10.99.0.99 accept")
    expect(until(lambda: state() == "changed"), "\"Changed\" after adding a rule", state())
    time.sleep(6)
    audits = len(tab.call("GET", "/audit?action=firewall.drift") or [])
    expect(audits == 1 and len(got) == 1, "reported once", f"{audits} audit entry, {len(got)} webhook")
    expect("10.99.0.99" in ruleset(), "the rule is left alone")
    tab.must("POST", "/firewall/resync")
    expect(until(lambda: state() == "unchanged") and "10.99.0.99" not in ruleset(), "a resync removes it")


def main():
    pub = network()
    hub()
    tab = Tab().login()
    s = tab.must("GET", "/settings")
    tab.must("PUT", "/settings", {**s, "wgSubnet": "10.8.0.0/24", "wgServerPublicKey": pub, "wgServerEndpoint": "192.0.2.1:51820", "wgClientDns": None,
                                  "allowedIpsMode": "MANUAL", "wgClientAllowedIps": "10.8.0.0/24, 10.20.0.0/16", "firewallDryRun": False})
    site = tab.must("POST", "/sites", {"name": "office", "cidr": "10.20.0.0/16", "description": "", "gatewayPeerId": None})["id"]
    server = resource(tab, site, "server", SERVER, 22)
    alice, bob = person(tab, "alice", True), person(tab, "bob", False)
    for p in (alice, bob):
        grant(tab, p["role"], server)
    settled(tab)
    for who in ("alice", "bob"):
        sh(f"ip netns exec {who} wg-quick up /root/{who}/wg0.conf")
    sessions = [("alice", Ssh("alice", True)), ("bob", Ssh("bob", True))]
    print("SSH from both devices through their tunnels works")
    quick_saves(tab, site, alice, sessions)
    withdrawal(tab, server, alice, bob)
    changed_by_hand(tab)


try:
    main()
except Exception as e:
    failures.append(str(e))
    print("\nSTOPPED:", e)
    print("".join(open(LOG).readlines()[-25:]) if os.path.exists(LOG) else "")
print(f"\n{'ALL OK' if not failures else str(len(failures)) + ' FAILED'}")
os._exit(1 if failures else 0)
