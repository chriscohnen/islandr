#!/usr/bin/env bash
#
# Islandr hub setup — Debian/Ubuntu, amd64 or arm64, fresh VPS.
#
#   sudo ./setup-hub.sh
#
# Checks prerequisites, downloads and verifies the release binary, creates the
# islandr user, sudoers entry, /etc/default/islandr and the systemd unit, then
# starts the service and prints what it installed.
#
# It does NOT touch your firewall: islandr starts in dry-run mode and applies
# nothing to WireGuard or nftables until you switch that off in the Admin
# Console. Installing over an active SSH-over-WireGuard session is safe.
#
# Needs: `wireguard` and `nftables` installed, a configured WireGuard
# interface (islandr manages peers, not the interface), ports 80+443 free,
# and access to github.com. The script stops with a fixable message if one of
# these is missing. NOT idempotent — clean up manually before re-running.
#
# Options (all optional):
#   WG_INTERFACE=wg1              interface name                (default wg0)
#   ISLANDR_VERSION=v0.20.0       pin a release                 (default latest)
#   ISLANDR_BINARY=/tmp/islandr   use a local build, no download
#   ISLANDR_HTTP_HOST=127.0.0.1   bind loopback for a reverse proxy
#   ISLANDR_HTTP_PORT=8080        + ISLANDR_HTTPS_PORT=8443
#   ISLANDR_MAX_HEAP=192m         cap the Java heap             (default 96m)
#   ISLANDR_SKIP_MEM_CHECK=1      install despite too little RAM
#   TRUSTED_PROXIES=127.0.0.1     reverse proxy in front: whose forwarded
#                                 header may name the real client (see below)
#   CLIENT_IP_HEADER=CF-Connecting-IP   which header carries it (default
#                                 X-Forwarded-For)
#
# Full walkthrough:      docs/install.md
# Why the unit and sudoers look the way they do: docs/install/hardening.md
# Reverse proxy setups:  docs/install/reverse-proxy.md

set -euo pipefail

WG_INTERFACE="${WG_INTERFACE:-wg0}"
ISLANDR_VERSION="${ISLANDR_VERSION:-latest}"
ISLANDR_BINARY="${ISLANDR_BINARY:-}"
ISLANDR_HTTP_HOST="${ISLANDR_HTTP_HOST:-0.0.0.0}"
ISLANDR_HTTP_PORT="${ISLANDR_HTTP_PORT:-80}"
ISLANDR_HTTPS_PORT="${ISLANDR_HTTPS_PORT:-443}"
# A native image with no -Xmx takes up to 80% of the host's RAM as its maximum
# heap and grows into it, so the resident figure is a share of whatever box it
# landed on rather than a property of the service. Capping it makes the number
# a constant. 96m is not the smallest that runs — it is the largest that keeps
# the worst case inside the 256 MB this guide asks for: measured on a 1 GB VPS,
# 236 MB resident during a discovery scan against a real subnet, 252.8 MB peak.
# The heap is the smaller half of that; image heap, the mapped binary, thread
# stacks and Netty's direct buffers are about 190 MB and -Xmx does not touch
# them, which is why halving the cap from 192m saved 38 MB and not 96.
ISLANDR_MAX_HEAP="${ISLANDR_MAX_HEAP:-96m}"
# Nothing is guessed here. Binding to loopback strongly suggests a proxy is in
# front, but it is not proof, and trusting an address that nothing sits behind
# is exactly the mistake this setting exists to prevent — so unset means nobody
# is trusted, and a failed login logs the proxy's own address.
TRUSTED_PROXIES="${TRUSTED_PROXIES:-}"
CLIENT_IP_HEADER="${CLIENT_IP_HEADER:-}"

REPO="chriscohnen/islandr"

fail() {
    echo ""
    echo "ERROR: $1"
    shift
    for line in "$@"; do echo "  $line"; done
    exit 1
}

# ---------------------------------------------------------------------------
# 1. Preflight — everything that makes the service fail *after* install
# ---------------------------------------------------------------------------
echo ">>> 1/8 Preflight"

[[ $EUID -eq 0 ]] || fail "This script must run as root." "sudo ./setup-hub.sh"

case "$(uname -m)" in
    x86_64)  ARCH=amd64 ;;
    aarch64) ARCH=arm64 ;;
    *) fail "Unsupported architecture: $(uname -m)." \
            "Release binaries exist for x86_64 (amd64) and aarch64 (arm64) only." ;;
esac
echo "  Architecture: $ARCH"

# Resolve real paths — sudoers must name the binary sudo actually executes.
WG_BIN="$(command -v wg || true)"
[[ -n "$WG_BIN" ]] || fail "WireGuard tools are not installed ('wg' not found)." \
    "sudo apt-get install -y wireguard"

NFT_BIN="$(command -v nft || true)"
[[ -n "$NFT_BIN" ]] || fail "nftables is not installed ('nft' not found)." \
    "sudo apt-get install -y nftables"
echo "  wg:  $WG_BIN"
echo "  nft: $NFT_BIN"

# islandr configures peers on an existing interface; without one it dies on
# the first wg call, after a seemingly successful install.
if "$WG_BIN" show "$WG_INTERFACE" >/dev/null 2>&1; then
    WG_PEERS="$("$WG_BIN" show "$WG_INTERFACE" peers | grep -c . || true)"
    echo "  Interface $WG_INTERFACE is up ($WG_PEERS peer(s) currently configured)."
else
    OTHER="$("$WG_BIN" show interfaces 2>/dev/null || true)"
    if [[ -n "$OTHER" ]]; then
        fail "WireGuard interface '$WG_INTERFACE' is not up, but these are:" \
             "  $OTHER" \
             "" \
             "Re-run with the right name:" \
             "  sudo WG_INTERFACE=<name> ./setup-hub.sh"
    fi
    if [[ -f "/etc/wireguard/$WG_INTERFACE.conf" ]]; then
        fail "/etc/wireguard/$WG_INTERFACE.conf exists but the interface is down." \
             "sudo systemctl enable --now wg-quick@$WG_INTERFACE"
    fi
    fail "No WireGuard interface is configured." \
         "Islandr manages peers on an existing interface, it does not create one." \
         "Create /etc/wireguard/$WG_INTERFACE.conf with a keypair and an [Interface]" \
         "section (Address, ListenPort, PrivateKey), then:" \
         "  sudo systemctl enable --now wg-quick@$WG_INTERFACE" \
         "See docs/install.md for a minimal example."
fi

# 256 MB is the documented floor (arc42 ch. 7), and below roughly 192 MB the
# native image is reliably SIGKILLed by the OOM killer mid-startup — a crash
# with no stack trace and nothing in the service journal. Not worth installing
# into, so this is a hard stop rather than a warning.
AVAIL_MB="$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)"
SWAP_MB="$(awk '/SwapTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)"
if [[ -z "${ISLANDR_SKIP_MEM_CHECK:-}" && "$AVAIL_MB" -gt 0 && $(( AVAIL_MB + SWAP_MB )) -lt 192 ]]; then
    fail "Not enough memory: ${AVAIL_MB} MB available, ${SWAP_MB} MB swap." \
         "Islandr needs ~256 MB. The kernel would kill it during startup with" \
         "SIGKILL and no error message." \
         "" \
         "Add a swap file:" \
         "  sudo fallocate -l 1G /swapfile && sudo chmod 600 /swapfile" \
         "  sudo mkswap /swapfile && sudo swapon /swapfile" \
         "  echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab" \
         "" \
         "or move to a larger instance. Override with ISLANDR_SKIP_MEM_CHECK=1" \
         "if you know this host frees up memory before islandr starts."
fi
echo "  Memory: ${AVAIL_MB} MB available, ${SWAP_MB} MB swap."
if [[ $(( AVAIL_MB + SWAP_MB )) -lt 256 ]]; then
    echo "  Tight — 256 MB is the recommended floor."
fi

# islandr terminates TLS itself, so a host already running nginx/caddy would
# install fine and then die on "Address already in use".
if command -v ss >/dev/null 2>&1; then
    BUSY=""
    for port in "$ISLANDR_HTTP_PORT" "$ISLANDR_HTTPS_PORT"; do
        HOLDER="$(ss -ltnpH "( sport = :$port )" 2>/dev/null | head -n1 || true)"
        if [[ -n "$HOLDER" ]]; then
            NAME="$(sed -n 's/.*users:(("\([^"]*\)".*/\1/p' <<<"$HOLDER")"
            BUSY+="    port $port — ${NAME:-unknown process}"$'\n'
        fi
    done
    if [[ -n "$BUSY" ]]; then
        fail "Ports are already in use:" \
             "" \
             "${BUSY%$'\n'}" \
             "Either stop that service, or install islandr behind it on loopback" \
             "ports and let the proxy keep 80/443:" \
             "" \
             "  sudo ISLANDR_HTTP_HOST=127.0.0.1 ISLANDR_HTTP_PORT=8080 \\" \
             "       ISLANDR_HTTPS_PORT=8443 ./setup-hub.sh" \
             "" \
             "See docs/install/reverse-proxy.md for both paths side by side."
    fi
    echo "  Ports $ISLANDR_HTTP_PORT and $ISLANDR_HTTPS_PORT are free."
else
    echo "  NOTE: 'ss' not found, skipping the port check. If ports"
    echo "  $ISLANDR_HTTP_PORT/$ISLANDR_HTTPS_PORT are taken, the service will fail to start."
fi

# A host firewall in front of islandr's own ports is the most common reason a
# running service looks dead from the outside. ufw never filters loopback, so a
# local curl succeeds and hides it.
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "^Status: active"; then
    UFW_RULES="$(ufw status 2>/dev/null || true)"
    UFW_MISSING=""
    for port in "$ISLANDR_HTTP_PORT" "$ISLANDR_HTTPS_PORT"; do
        grep -qE "^${port}[[:space:]/]" <<<"$UFW_RULES" || UFW_MISSING+="$port "
    done
    if [[ -n "$UFW_MISSING" ]]; then
        echo "  NOTE: ufw is active and has no rule for port(s): ${UFW_MISSING% }"
        echo "  A local curl will still work — ufw does not filter loopback — while"
        echo "  browsers, tunnel clients included, get nothing. Allow them on the"
        echo "  interface you administer over:"
        for port in $UFW_MISSING; do
            echo "    sudo ufw allow in on $WG_INTERFACE to any port $port proto tcp"
        done
    else
        echo "  ufw is active and already has rules for $ISLANDR_HTTP_PORT/$ISLANDR_HTTPS_PORT."
    fi
fi

# ---------------------------------------------------------------------------
# 2. Binary
# ---------------------------------------------------------------------------
echo ">>> 2/8 Binary"

STAGED=/tmp/islandr.staged
trap 'rm -f "$STAGED" "$STAGED.sha256"' EXIT

if [[ -n "$ISLANDR_BINARY" ]]; then
    [[ -f "$ISLANDR_BINARY" ]] || fail "ISLANDR_BINARY=$ISLANDR_BINARY does not exist."
    echo "  Using local binary: $ISLANDR_BINARY (no download, no checksum check)"
    cp "$ISLANDR_BINARY" "$STAGED"
else
    command -v curl >/dev/null 2>&1 || fail "curl is not installed." "sudo apt-get install -y curl"

    # Name the release behind "latest": what the sudoers file may contain
    # depends on it (step 4).
    if [[ "$ISLANDR_VERSION" == "latest" ]]; then
        LATEST_URL="$(curl -fsSLI -o /dev/null -w '%{url_effective}' "https://github.com/$REPO/releases/latest" || true)"
        ISLANDR_VERSION="${LATEST_URL##*/}"
        [[ "$ISLANDR_VERSION" == v[0-9]* ]] || fail "Could not find the latest release." \
            "Check that this host can reach github.com, or name a version:" \
            "  sudo ISLANDR_VERSION=v1.8.0 bash setup-hub.sh"
    fi
    BASE="https://github.com/$REPO/releases/download/$ISLANDR_VERSION"
    ASSET="islandr-runner-linux-$ARCH"

    echo "  Downloading $ASSET ($ISLANDR_VERSION)..."
    curl -fsSL "$BASE/$ASSET" -o "$STAGED" \
        || fail "Download failed: $BASE/$ASSET" \
                "Check the version tag and that this host can reach github.com."
    curl -fsSL "$BASE/$ASSET.sha256" -o "$STAGED.sha256" \
        || fail "Checksum file download failed: $BASE/$ASSET.sha256"

    # Compare digests directly — older releases ship a .sha256 naming the
    # asset by its build-time path, which `sha256sum -c` cannot resolve here.
    EXPECTED="$(awk '{print $1}' "$STAGED.sha256")"
    ACTUAL="$(sha256sum "$STAGED" | awk '{print $1}')"
    [[ "$EXPECTED" == "$ACTUAL" ]] || fail "Checksum mismatch — refusing to install." \
        "expected: $EXPECTED" "actual:   $ACTUAL"
    echo "  Checksum OK ($ACTUAL)"

    # Licence notices of the same release (ship-licence-notices): the EUPL for
    # Islandr and the third-party licences of the libraries in the binary.
    # Releases before 1.3.0 have none — warn, never stop the install.
    install -d -m 0755 /usr/share/doc/islandr
    for doc in LICENSE NOTICE THIRD-PARTY-NOTICES.txt; do
        curl -fsSL "$BASE/$doc" -o "/usr/share/doc/islandr/$doc" \
            && chmod 0644 "/usr/share/doc/islandr/$doc" \
            || echo "  Warning: $doc not found in release $ISLANDR_VERSION — licence notices skipped."
    done
fi

# ---------------------------------------------------------------------------
# 3. User + directories
# ---------------------------------------------------------------------------
echo ">>> 3/8 User and directories"

if id islandr &>/dev/null; then
    echo "  User 'islandr' already exists, skipping."
else
    useradd -r -s /usr/sbin/nologin -d /var/lib/islandr -m islandr
fi

install -d -o islandr -g islandr /opt/islandr
install -d -o islandr -g islandr /var/lib/islandr/data

# Preshared keys. wg reads a PSK only from a file (argv is world readable), and
# on Ubuntu 26.04 an enforcing AppArmor profile lets wg read files only under
# /etc/wireguard — root included. Islandr gets its own subdirectory there;
# <iface>.conf and the server key are not touched. The profile also denies wg
# dac_override, so root reads by the ordinary permission bits like anyone
# else: the directory is owned by the service user (it writes there) and
# setgid root, so each key file is born in group root, and the service makes
# it 0640 — readable by its owner and by group root, by nobody else. To reach it the service user must pass through /etc/wireguard:
# group islandr, execute only. Without read nobody can list the directory, and
# its files keep their own modes. Same block in islandr-proxy/install.sh and
# islandr-proxy/install-proxy.sh.
[[ -d /etc/wireguard ]] || install -d -m 0700 -o root -g root /etc/wireguard
case "$(stat -c %G /etc/wireguard)" in
    root|islandr)
        chgrp islandr /etc/wireguard
        chmod g+x,g-rw /etc/wireguard
        ;;
    *)
        echo "  NOTE: /etc/wireguard belongs to group '$(stat -c %G /etc/wireguard)' — left as it is."
        echo "        Preshared keys on Ubuntu 26.04 need the islandr user to pass through it."
        ;;
esac
install -d -m 2750 -o islandr -g root /etc/wireguard/islandr

install -o islandr -g islandr -m 0755 "$STAGED" /opt/islandr/islandr

# ---------------------------------------------------------------------------
# 4. sudoers entry (Option B: sudo instead of CAP_NET_ADMIN)
# ---------------------------------------------------------------------------
echo ">>> 4/8 sudoers entry (interface: $WG_INTERFACE)"

# Whether the release being installed is older than $1. A local binary counts as
# current: its version cannot be read from outside.
older_than() {
    [[ -z "$ISLANDR_BINARY" ]] || return 1
    local v="${ISLANDR_VERSION#v}"
    [[ "$v" != "$1" && "$(printf '%s\n' "$v" "$1" | sort -V | head -1)" == "$v" ]]
}

# Peer changes go through a root-owned helper that checks every argument.
# `wg set <interface> *` would also allow `preshared-key <any root-only file>`,
# which `wg show ... dump` then prints. Releases before 1.8.0 do not know the
# helper and call wg themselves. They get the old grant and no helper: Islandr
# uses the helper as soon as it is there, so one without its sudoers line would
# stop every peer change after an update.
WG_HELPER=/usr/local/libexec/islandr-wg
if older_than 1.8.0; then
    WG_SET="$WG_BIN set $WG_INTERFACE"
    echo "  $ISLANDR_VERSION changes peers with wg directly; granting 'wg set $WG_INTERFACE *'."
    echo "  After an update to 1.8.0 or later, narrow it: docs/install.md, \"Narrowing the wg grant\"."
else
    WG_SET="$WG_HELPER set $WG_INTERFACE"
    install -d -m 0755 -o root -g root /usr/local/libexec
    # docs/install/islandr-wg, inline because this script is downloaded on its
    # own. A test keeps the two equal.
    cat > "$WG_HELPER" <<'ISLANDR_WG'
#!/bin/bash -p
#
# islandr-wg — changes WireGuard peers for the islandr service, nothing else.
#
# Installed as /usr/local/libexec/islandr-wg, owned by root. The sudoers file
# lets the islandr user run this instead of `wg set <interface> *`, because that
# wildcard also allows `preshared-key <any file>`: wg reads the file as root,
# and `wg show <interface> dump` prints what it read (ADR-0011).
#
#   islandr-wg set <interface> peer <key> remove
#   islandr-wg set <interface> peer <key> allowed-ips <cidr>[,<cidr>...]
#   islandr-wg set <interface> peer <key> preshared-key /dev/stdin allowed-ips <...>
#   islandr-wg set <interface> peer <key> preshared-key /dev/null  allowed-ips <...>
#
# The preshared key arrives on standard input, never as a path: a path could be
# a symlink, or be swapped between the check and the read. /dev/null clears it.
#
# Assume the caller is hostile. Nothing read from standard input is printed.

set -euo pipefail
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
LC_ALL=C
export PATH LC_ALL

refuse() {
    echo "islandr-wg: refused: $1" >&2
    exit 2
}

# 32 bytes in base64, in the one spelling wg accepts.
KEY_FORMAT='^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=$'
CIDR='[0-9A-Fa-f.:]+/[0-9]{1,3}'
CIDRS_FORMAT="^$CIDR(,$CIDR)*\$"
# wg-quick's rule for interface names; the first character rules out options.
INTERFACE_FORMAT='^[A-Za-z0-9_][A-Za-z0-9_=+.-]{0,14}$'

[[ $# -ge 5 && "$1" == set && "$3" == peer ]] || refuse "only 'set <interface> peer <key> ...' is allowed"
[[ "$2" =~ $INTERFACE_FORMAT ]] || refuse "not an interface name"
[[ "$4" =~ $KEY_FORMAT ]] || refuse "not a public key"
PEER=(set "$2" peer "$4")
shift 4

if [[ $# -eq 1 && "$1" == remove ]]; then
    exec wg "${PEER[@]}" remove
fi

if [[ $# -eq 2 && "$1" == allowed-ips ]]; then
    [[ "$2" =~ $CIDRS_FORMAT ]] || refuse "not a list of networks"
    exec wg "${PEER[@]}" allowed-ips "$2"
fi

if [[ $# -eq 4 && "$1" == preshared-key && "$3" == allowed-ips ]]; then
    [[ "$4" =~ $CIDRS_FORMAT ]] || refuse "not a list of networks"
    case "$2" in
        /dev/null)
            exec wg "${PEER[@]}" preshared-key /dev/null allowed-ips "$4"
            ;;
        /dev/stdin)
            # Read it here and hand it on through a pipe of our own. wg would
            # reopen the caller's /dev/stdin as root, whatever that points to;
            # and under the AppArmor profile of Ubuntu 26.04 it can only open a
            # pipe that root owns (ADR-0034).
            PSK=""
            IFS= read -r -t 5 -n 64 PSK 2>/dev/null || true
            [[ "$PSK" =~ $KEY_FORMAT ]] || refuse "standard input is not a preshared key"
            printf '%s\n' "$PSK" | wg "${PEER[@]}" preshared-key /dev/stdin allowed-ips "$4"
            exit
            ;;
        *)
            refuse "a preshared key is read from standard input only"
            ;;
    esac
fi

refuse "only remove, allowed-ips and preshared-key are allowed"
ISLANDR_WG
    chown root:root "$WG_HELPER"
    chmod 0755 "$WG_HELPER"
fi

# The file nft may read. Islandr stages its ruleset at one fixed path,
# /var/lib/islandr/islandr-nft-current.nft. Releases before 1.2.0 used a fresh
# islandr-nft-<random>.nft per call, so the grant has always been a pattern —
# and that pattern still matches the fixed name, which keeps a pinned older
# ISLANDR_VERSION working with this script. sudo-rs (Ubuntu 26.04 and later)
# refuses a pattern in a command argument, so where visudo rejects it the grant
# names the exact path instead. Releases before 1.2.0 cannot apply rules there.
NFT_STAGED_PATTERN="/var/lib/islandr/islandr-nft-*.nft"
NFT_STAGED_EXACT="/var/lib/islandr/islandr-nft-current.nft"
NFT_STAGED="$NFT_STAGED_PATTERN"
# Checked in a temp file, mode 0440 like the real one, so neither sudo reads it
# nor visudo rejects it for its permissions instead of its syntax.
SUDOERS_PROBE=$(mktemp)
printf 'islandr ALL=(root) NOPASSWD: %s -f %s\n' "$NFT_BIN" "$NFT_STAGED_PATTERN" > "$SUDOERS_PROBE"
chmod 0440 "$SUDOERS_PROBE"
if ! visudo -c -f "$SUDOERS_PROBE" >/dev/null 2>&1; then
    NFT_STAGED="$NFT_STAGED_EXACT"
    echo "  This host's sudo does not accept a pattern in a command argument (sudo-rs);"
    echo "  granting the exact staging path instead."
    if older_than 1.2.0; then
        echo "  NOTE: $ISLANDR_VERSION stages its ruleset under another name and cannot"
        echo "        apply firewall rules on this host. Use 1.2.0 or later here."
    fi
fi
rm -f "$SUDOERS_PROBE"

cat > /etc/sudoers.d/islandr <<SUDOERS
# Islandr service user: scoped sudo for nft and wg only (ADR-0011).
# See docs/install/hardening.md before editing — the staging path, the absolute
# paths and the interface name are all load-bearing.
islandr ALL=(root) NOPASSWD: $NFT_BIN -c -f $NFT_STAGED
islandr ALL=(root) NOPASSWD: $NFT_BIN -f $NFT_STAGED
islandr ALL=(root) NOPASSWD: $NFT_BIN delete table inet islandr
# Read-only: lets Islandr see other firewalls (ufw, Docker) whose forward chain
# can still drop what it accepts, and notice changes made to its own table by
# hand. Without this line both checks are skipped.
islandr ALL=(root) NOPASSWD: $NFT_BIN -j list ruleset
# Hands over from the fail-closed boot ruleset to islandr's own (ADR-0031).
# islandr never creates this table, it only removes it once its own is live.
islandr ALL=(root) NOPASSWD: $NFT_BIN list table inet islandr-boot
islandr ALL=(root) NOPASSWD: $NFT_BIN delete table inet islandr-boot
islandr ALL=(root) NOPASSWD: $WG_SET *
islandr ALL=(root) NOPASSWD: $WG_BIN show $WG_INTERFACE dump
# Network diagnostics (ADR-0025) need no entry: ping and tracepath do not run
# through sudo. See hardening.md if pings fail with "Operation not permitted".
SUDOERS
chmod 0440 /etc/sudoers.d/islandr

if ! visudo -c -f /etc/sudoers.d/islandr >/dev/null; then
    echo "ERROR: sudoers syntax broken — removing the file."
    rm /etc/sudoers.d/islandr
    exit 1
fi

# The activity poller makes sudo's "wg show" calls noisy in the journal. Do
# NOT silence that with `Defaults!cmnd_alias !pam_session` — it breaks every
# sudo call under ProtectSystem=strict. See hardening.md.

# ---------------------------------------------------------------------------
# 5. Env file with configuration variables
# ---------------------------------------------------------------------------
echo ">>> 5/8 /etc/default/islandr"

ADMIN_PW="$(openssl rand -base64 24)"

# Key for "encrypted" private-key retention (ADR-0007) — without it only
# "never"/"plaintext" are selectable. Upgradable to a TPM2-bound
# systemd-creds key later, see docs/install.md section 10.
ENCRYPTION_KEY="$(openssl rand -base64 32)"

cat > /etc/default/islandr <<ENV
# Local admin (recovery user) — empty variable = login disabled, /api/v1/auth/login -> 503.
ISLANDR_ADMIN_USER=admin
ISLANDR_ADMIN_PASSWORD=$ADMIN_PW

# Private key retention (ADR-0007)
ISLANDR_ENCRYPTION_KEY=$ENCRYPTION_KEY

# WireGuard / nftables
ISLANDR_WG_INTERFACE=$WG_INTERFACE
ISLANDR_WG_MODE=real
ISLANDR_NFT_MODE=real
ISLANDR_USE_SUDO=true
# Device discovery (ADR-0014) and network diagnostics (ADR-0025) are real by
# default. ISLANDR_DISCOVERY_MODE=mock / ISLANDR_DIAG_MODE=mock simulate them.

# Database
QUARKUS_DATASOURCE_JDBC_URL=jdbc:sqlite:/var/lib/islandr/data/islandr.db

# islandr terminates TLS itself (ADR-0015) and can provision a Let's Encrypt
# certificate (ADR-0019) — port 80 must stay publicly reachable for the ACME
# HTTP-01 challenge, always, even after a certificate is issued.
# Behind a reverse proxy instead: 127.0.0.1 + 8080/8443, see reverse-proxy.md.
QUARKUS_HTTP_HOST=$ISLANDR_HTTP_HOST

# Behind a reverse proxy, the address islandr sees on every request is the
# proxy's — and a ban on that bans everyone, including you. These name whose
# forwarded header may be believed, and which header it is.
#
# They act as the DEFAULT: a value set in the Admin Console (Settings ->
# Reverse proxy) wins, and while that field is empty these lines apply, at
# every start. So they can still be corrected here later — but clearing the
# field in the console will not stick across a restart until these are cleared
# too. Empty = nobody may speak for a client, which is the safe default.
# See docs/install/fail2ban.md.
ISLANDR_AUTH_TRUSTED_PROXIES=$TRUSTED_PROXIES
ISLANDR_AUTH_CLIENT_IP_HEADER=$CLIENT_IP_HEADER
QUARKUS_HTTP_PORT=$ISLANDR_HTTP_PORT
QUARKUS_HTTP_SSL_PORT=$ISLANDR_HTTPS_PORT

QUARKUS_LOG_LEVEL=INFO
ENV
chown root:islandr /etc/default/islandr
chmod 0640 /etc/default/islandr

echo ""
echo "  ===================================================================="
echo "  ADMIN PASSWORD (note it down now! otherwise it's only in /etc/default/islandr):"
echo "  $ADMIN_PW"
echo "  ===================================================================="
echo ""

# ---------------------------------------------------------------------------
# 6. systemd unit
# ---------------------------------------------------------------------------
echo ">>> 6/8 systemd unit"

# @WG_INTERFACE@ below is substituted after the heredoc: the unit is written
# unexpanded (quoted delimiter) so nothing else in it can be interpolated by
# accident, and the interface name is the one thing that must be.
cat > /etc/systemd/system/islandr.service <<'UNIT'
[Unit]
Description=Islandr — WireGuard access management
After=network-online.target
Wants=network-online.target

# Ordering only, no dependency: islandr must not start or stop the tunnel.
# nftables rules do not survive a reboot, and islandr applies its table at
# startup — so if wg-quick came up first, every peer written in the interface
# config could forward unfiltered until islandr was ready. Starting islandr
# first closes that window: the table matches on `iifname`, which is resolved
# per packet, so it is already in place when the interface appears. The peers
# islandr manages are pushed by the activity poller once the interface is up.
Before=wg-quick@@WG_INTERFACE@.service

StartLimitIntervalSec=300
StartLimitBurst=5

[Service]
User=islandr
Group=islandr
WorkingDirectory=/var/lib/islandr
EnvironmentFile=/etc/default/islandr
ExecStart=/opt/islandr/islandr -Xmx@MAX_HEAP@

# Do not "harden" the next four lines without reading
# docs/install/hardening.md — NoNewPrivileges=true and a CapabilityBoundingSet
# each break every sudo nft/wg call, silently, until the first one runs.
NoNewPrivileges=false
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/var/lib/islandr
# Short-lived preshared-key files — the one place wg may read a key from on
# Ubuntu 26.04 (AppArmor). The leading '-' keeps the unit starting on a host
# where the directory does not exist; Islandr then falls back to its old
# location, which works everywhere that profile does not exist.
ReadWritePaths=-/etc/wireguard/islandr
PrivateTmp=true

# Lets the unprivileged user bind 80/443 (TLS) and 53 (resource DNS). Grants
# nothing else — not root, not CAP_NET_ADMIN.
AmbientCapabilities=CAP_NET_BIND_SERVICE

# Slow on purpose: a crash loop at 3s floods the journal past the first, only
# useful stack trace. StartLimit* above gives up rather than looping forever.
Restart=on-failure
RestartSec=10

[Install]
WantedBy=multi-user.target
UNIT
sed -i -e "s|@WG_INTERFACE@|${WG_INTERFACE}|" \
       -e "s|@MAX_HEAP@|${ISLANDR_MAX_HEAP}|" /etc/systemd/system/islandr.service

systemctl daemon-reload

# ---------------------------------------------------------------------------
# 7. Fail-closed boot ruleset (ADR-0031)
# ---------------------------------------------------------------------------
echo ">>> 7/8 fail-closed boot ruleset"

# Islandr's nftables table is built from the database and applied at startup,
# and it does not survive a reboot. If islandr then fails to start — OOM-killed
# on a small hub, or refusing a migrated schema — the tunnel comes up anyway,
# carrying the peers written in the interface config, and the kernel's own
# FORWARD policy is `accept` because nothing else is loaded. The VPN appears to
# work while access control is simply not running.
#
# This table exists from boot and drops exactly that traffic. Islandr removes
# it once its own table is live, so there is never a moment with neither. Note
# what it does NOT do: forwarding that has nothing to do with the tunnel —
# Docker, a second interface — is accepted, so installing islandr does not
# quietly take down the rest of the host.
install -d -m 0755 /etc/islandr
cat > /etc/islandr/boot.nft <<'BOOTNFT'
# Generated by setup-hub.sh — islandr removes this table at runtime, it never
# writes this file. /etc/nftables.conf is deliberately left alone: two writers
# on one artifact is the problem ADR-0030 avoids for the WireGuard config.
table inet islandr-boot {
    chain forward {
        type filter hook forward priority 0; policy accept;
        iifname "@WG_INTERFACE@" drop
        oifname "@WG_INTERFACE@" drop
    }
}
BOOTNFT
sed -i "s|@WG_INTERFACE@|${WG_INTERFACE}|g" /etc/islandr/boot.nft
chmod 0644 /etc/islandr/boot.nft

cat > /etc/systemd/system/islandr-boot-firewall.service <<'BOOTUNIT'
[Unit]
Description=Islandr — fail-closed boot ruleset (removed once Islandr is enforcing)
Documentation=https://github.com/chriscohnen/islandr/blob/main/docs/adr/0031-fail-closed-boot-ruleset.md
DefaultDependencies=no
After=nftables.service
Before=wg-quick@@WG_INTERFACE@.service network-pre.target
Wants=network-pre.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=@NFT_BIN@ -f /etc/islandr/boot.nft
# Removing it by hand is the documented recovery when the handover fails.
ExecStop=-@NFT_BIN@ delete table inet islandr-boot

[Install]
WantedBy=multi-user.target
BOOTUNIT
sed -i -e "s|@WG_INTERFACE@|${WG_INTERFACE}|g" -e "s|@NFT_BIN@|${NFT_BIN}|g" \
    /etc/systemd/system/islandr-boot-firewall.service

systemctl daemon-reload
systemctl enable islandr-boot-firewall.service
# Not started here: the ruleset would drop tunnel traffic until islandr comes
# up and hands over, and on a first install islandr starts with firewall writes
# paused. It takes effect at the next reboot, by which time enforcement is
# either active or the Admin Console says why it is not.

# ---------------------------------------------------------------------------
# 8. Start
# ---------------------------------------------------------------------------
echo ">>> 8/8 Starting service"

systemctl enable islandr
systemctl start islandr

# Give it a moment to boot
sleep 4

systemctl --no-pager status islandr || true

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
if [[ "$ISLANDR_HTTP_HOST" == "0.0.0.0" ]]; then
    LISTEN_NOTE="http://<host>:$ISLANDR_HTTP_PORT and https://<host>:$ISLANDR_HTTPS_PORT
  Port $ISLANDR_HTTP_PORT must stay open in your firewall/security group for Let's
  Encrypt's HTTP-01 challenge, even once a real certificate is issued.
  Running a reverse proxy instead? Set QUARKUS_HTTP_HOST=127.0.0.1 plus loopback
  ports in /etc/default/islandr, then: sudo systemctl restart islandr
  See docs/install/reverse-proxy.md for both paths side by side."
else
    LISTEN_NOTE="http://$ISLANDR_HTTP_HOST:$ISLANDR_HTTP_PORT and https://$ISLANDR_HTTP_HOST:$ISLANDR_HTTPS_PORT"
    # Bound to loopback with nothing trusted: every failed login will log the
    # proxy's address, and a fail2ban jail on that would ban the proxy — which
    # is everyone, including whoever is reading this.
    if [[ -z "$TRUSTED_PROXIES" ]]; then
        LISTEN_NOTE+="
  A reverse proxy in front? Then failed logins log ITS address, not the
  client's. Set the proxy's address under Settings -> Security in the Admin
  Console (or re-run with TRUSTED_PROXIES=...) before enabling fail2ban —
  a jail on the proxy's address locks out everybody. docs/install/fail2ban.md"
    fi
    if [[ "$ISLANDR_HTTP_HOST" == "127.0.0.1" || "$ISLANDR_HTTP_HOST" == "localhost" ]]; then
        WG_IP="$(ip -4 -o addr show "$WG_INTERFACE" 2>/dev/null | awk '{print $4}' | cut -d/ -f1 | head -n1)"
        LISTEN_NOTE+="
  LOOPBACK ONLY — reachable from this host, and from nothing else. A local
  curl will succeed while a browser, including one coming in over the
  WireGuard tunnel, gets no connection at all.

  That is correct if a reverse proxy on this host front-ends islandr.
  To reach the console over the tunnel instead, bind to ${WG_INTERFACE}'s
  address (still not exposed publicly):
    sudo sed -i 's|^QUARKUS_HTTP_HOST=.*|QUARKUS_HTTP_HOST=${WG_IP:-<wg-address>}|' /etc/default/islandr
    sudo systemctl restart islandr
  Or 0.0.0.0 to listen on every interface, public one included.
  See docs/install/reverse-proxy.md."
    else
        LISTEN_NOTE+="
  Point your reverse proxy at these ports. Public port 80 must still reach the
  proxy and be forwarded for the ACME HTTP-01 challenge.
  See docs/install/reverse-proxy.md."
    fi
fi

if [[ -n "${UFW_MISSING:-}" ]]; then
    LISTEN_NOTE+="

  ufw is active with no rule for port(s) ${UFW_MISSING% } — until you add one,
  only this host itself can connect:"
    for port in $UFW_MISSING; do
        LISTEN_NOTE+="
    sudo ufw allow in on $WG_INTERFACE to any port $port proto tcp"
    done
fi

if systemctl is-active --quiet islandr; then
    STATE="running"
else
    STATE="NOT running — diagnosis below"
    echo ""
    echo "  ==================================================================="
    echo "  The service did not come up. Last log lines:"
    echo "  ==================================================================="
    journalctl -u islandr -b --no-pager -n 40 | sed 's/^/  /' || true
    echo ""

    # A native image killed by SIGKILL usually means the kernel ran out of
    # memory, not that islandr failed — the journal above shows no stack trace
    # in that case, so say it explicitly.
    if journalctl -u islandr -b --no-pager | grep -q "status=9/KILL"; then
        echo "  The process was SIGKILLed, which islandr never does to itself."
        # dmesg can be restricted (kernel.dmesg_restrict), so read the kernel
        # ring buffer through the journal as well before giving up on it.
        KERNLOG="$( { dmesg 2>/dev/null; journalctl -k -b --no-pager 2>/dev/null; } | grep -iE "oom-kill|out of memory|killed process" || true)"
        if grep -qi "islandr" <<<"$KERNLOG"; then
            echo "  The kernel OOM killer took it — this host has too little free RAM:"
            free -m | sed 's/^/    /'
            echo ""
            echo "  Add a swap file, then start the service again:"
            echo "    sudo fallocate -l 1G /swapfile && sudo chmod 600 /swapfile"
            echo "    sudo mkswap /swapfile && sudo swapon /swapfile"
            echo "    echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab"
            echo "    sudo systemctl start islandr"
        else
            echo "  No OOM entry found for islandr, but the kernel log may be"
            echo "  restricted. Check by hand:"
            echo "    sudo dmesg -T | grep -iE 'oom|killed process'"
            echo "    sudo journalctl -k -b | grep -iE 'oom|killed process'"
            echo "    free -m"
        fi
        echo ""
    fi

    echo "  Reproduce it in the foreground, with the same environment, to get"
    echo "  the full startup output:"
    echo "    sudo systemctl stop islandr"
    echo "    sudo -u islandr env \$(grep -vE '^#|^\$' /etc/default/islandr | xargs) \\"
    echo "         /opt/islandr/islandr"
    echo ""
fi

HELPER_LINE=""
[[ ! -x "$WG_HELPER" ]] || HELPER_LINE="  $WG_HELPER     checks and applies peer changes"$'\n'

cat <<SUMMARY

====================================================================
Islandr is installed. Service: $STATE

Installed files
  /opt/islandr/islandr              the binary
  /var/lib/islandr/data/islandr.db  SQLite database (created on first start)
  /etc/default/islandr              configuration (0640, root:islandr)
  /etc/sudoers.d/islandr            scoped sudo for $NFT_BIN + $WG_BIN
$HELPER_LINE  /etc/systemd/system/islandr.service
  /var/lib/islandr                  service user home / working directory

Firewall writes are PAUSED (dry-run)
  Nothing has been written to WireGuard or nftables. Islandr generates and
  validates the ruleset but does not apply it. The Dashboard shows a banner
  while this is on.

  Turn it off in Settings -> Firewall once the generated ruleset looks right:
    sudo nft list table inet islandr    # empty until you activate
  If you reach this host through $WG_INTERFACE, check the ruleset first — an
  activated policy that drops your own session locks you out. Recovery is
  console/rescue access on the provider side, plus:
    sudo nft delete table inet islandr

Reaching the console by name, with no domain
  Peers can resolve the hub as hub.islandr.internal once the DNS resolver is on
  (Settings -> DNS). No public CA can issue a certificate for that name — it
  belongs to nobody, so there is nothing to prove ownership of. Settings -> TLS
  offers a self-signed one for it and shows its SHA-256 fingerprint. Compare
  that fingerprint once in the browser and accept it; if it ever changes
  without you creating a new certificate, stop and find out why.
  With your own domain, ignore all of this and put a reverse proxy in front —
  see docs/install/reverse-proxy.md.

Managing the service
  sudo systemctl status islandr        state and last log lines
  sudo systemctl restart islandr       after editing /etc/default/islandr
  sudo systemctl stop islandr
  sudo systemctl start islandr
  sudo systemctl disable --now islandr stop and remove from boot

Logs
  sudo journalctl -u islandr -f        follow live
  sudo journalctl -u islandr -n 200    last 200 lines
  sudo journalctl -u islandr -p err    errors only
  sudo journalctl -u islandr -b        this boot

WireGuard state (islandr manages the peers on this interface)
  sudo wg show $WG_INTERFACE
  sudo nft list table inet islandr

Removing it again
  sudo systemctl disable --now islandr
  sudo rm /etc/systemd/system/islandr.service /etc/sudoers.d/islandr /etc/default/islandr
  sudo rm -f $WG_HELPER
  sudo systemctl daemon-reload
  sudo rm -rf /opt/islandr /var/lib/islandr   # deletes the database too
  sudo userdel islandr

Listening on
  $LISTEN_NOTE

Smoke test through an SSH tunnel:
  ssh -L 8443:127.0.0.1:443 USER@HOST
  # then locally: https://localhost:8443 (dummy cert until you configure one)
====================================================================
SUMMARY
