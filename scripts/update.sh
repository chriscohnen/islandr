#!/usr/bin/env bash
# update.sh — install the latest Islandr release (including RCs) on a production hub
#
# Usage:
#   sudo bash update.sh               # latest stable release
#   sudo bash update.sh --pre         # latest release including release candidates
#   sudo bash update.sh v0.9.0        # specific version
#   sudo bash update.sh v0.9.0-rc.5   # specific RC
#   sudo bash update.sh --rollback    # undo the last update from its backups
#
# "Stable" means what GitHub's /releases/latest returns: the newest release
# that is neither a draft nor a prerelease — the same one Islandr's own version
# check in the Admin Console compares against. Release candidates are for
# testing a hub before the real thing and are never picked up by default.
#
# Requires: curl, sha256sum, systemctl (sqlite3 for the database backup)
# Assumes the standard install layout from docs/install.md and setup-hub.sh:
#   binary  →  /opt/islandr/islandr
#   service →  islandr.service (systemd)
#   data    →  /var/lib/islandr/data/islandr.db
#
# Before swapping the binary this takes two backups: the current binary
# (islandr.prev) and a hot copy of the database (islandr.db.prev). If the new
# version does not come up, both are restored and the old version is started
# again, so a failed update ends where it began rather than on a hub with no
# working binary.
#
# The database backup is not optional paranoia: Flyway migrates at startup, so
# a version that migrates and *then* fails leaves a schema the previous binary
# refuses to validate. Restoring the binary alone would not start either.

set -euo pipefail

REPO="chriscohnen/islandr"
INSTALL_BIN="/opt/islandr/islandr"
PREV_BIN="/opt/islandr/islandr.prev"
DB_PATH="${DB_PATH:-/var/lib/islandr/data/islandr.db}"
PREV_DB="${DB_PATH}.prev"
SERVICE="islandr"
# Seconds to watch the new version before calling the update good. Must exceed
# the unit's RestartSec (10) so a process that starts, dies, and gets restarted
# is not mistaken for a healthy one.
SETTLE_SECONDS="${SETTLE_SECONDS:-15}"
API_BASE="https://api.github.com/repos/${REPO}"
DL_BASE="https://github.com/${REPO}/releases/download"

# ── helpers ───────────────────────────────────────────────────────────────────
die()  { printf '\nERROR: %s\n' "$*" >&2; exit 1; }
info() { printf '  %s\n' "$*"; }

# The fail-closed boot ruleset (ADR-0031) shipped in 0.22.0, and a hub installed
# before that never got it — an update swaps the binary and deliberately touches
# nothing under /etc/systemd, so it cannot arrive on its own. Without it a reboot
# brings the tunnel up carrying the peers from the interface config while the
# kernel's FORWARD policy is still `accept`: the VPN works and access control is
# simply not running. Saying so after an update is the only way such a hub ever
# finds out, which is why this prints rather than stays quiet.
check_boot_firewall() {
  if systemctl list-unit-files islandr-boot-firewall.service --no-legend 2>/dev/null | grep -q .; then
    return 0
  fi
  [[ -f /etc/systemd/system/islandr-boot-firewall.service ]] && return 0
  printf '\nNOTE: this hub has no fail-closed boot ruleset.\n'
  printf '  islandr-boot-firewall.service is not installed, so after a reboot the\n'
  printf '  tunnel forwards unfiltered until Islandr has applied its own nftables\n'
  printf '  table. Hubs set up before 0.22.0 never received it and no update adds\n'
  printf '  it. Adding it by hand takes about a minute:\n'
  printf '  https://github.com/chriscohnen/islandr/blob/main/docs/install.md#adopting-the-fail-closed-boot-ruleset\n'
}

# sudo-rs (the sudo of Ubuntu 26.04 and later) refuses a pattern in a command
# argument and skips such a line — measured: the rest of the file still works,
# sudo itself still works, only that line is gone. Every hub set up before
# 1.2.0 grants nft its staging file by a pattern, so on a host upgraded to 26.04
# Islandr can no longer apply a single firewall change: the last ruleset stays
# in the kernel and every later grant or revocation fails. An update touches
# nothing under /etc, so it says so, loudly, wherever both are true.
check_sudo_rs() {
  sudo --version 2>/dev/null | head -1 | grep -q 'sudo-rs' || return 0
  grep -qF 'islandr-nft-*.nft' /etc/sudoers.d/islandr 2>/dev/null || return 0
  printf '\nWARNING: Islandr cannot apply firewall changes on this host.\n'
  printf '  Its sudo is sudo-rs, which ignores the two nft lines in /etc/sudoers.d/islandr\n'
  printf '  because they contain a pattern. The ruleset already in the kernel stays, but\n'
  printf '  no grant or revocation made from now on reaches it. Replacing the two lines\n'
  printf '  takes a minute:\n'
  printf '  https://github.com/chriscohnen/islandr/blob/main/docs/install.md#sudo-rs-on-ubuntu-2604\n'
}

# Preshared keys reach wg only as a file, and Ubuntu 26.04 ships an enforcing
# AppArmor profile that lets wg read files only under /etc/wireguard — root
# included. Since 1.2.0 Islandr writes them to /etc/wireguard/islandr, which
# setup-hub.sh creates and opens in the unit (ProtectSystem=strict keeps /etc
# read-only otherwise). A hub set up before that has neither, and an update
# touches nothing under /etc, so it says so — but only where the profile
# exists. Everywhere else the old location still works and there is nothing to
# report. Melden, nicht ersetzen, like the boot ruleset above.
check_psk_dir() {
  [[ -f /etc/apparmor.d/wg ]] || return 0
  local missing=()
  if [[ ! -d /etc/wireguard/islandr ]]; then
    missing+=("the directory /etc/wireguard/islandr")
  elif [[ "$(stat -c '%a %U %G' /etc/wireguard/islandr 2>/dev/null)" != "2750 islandr root" ]]; then
    # Group root and setgid are what let root's wg read the key at all — the
    # profile takes away its dac_override. Present but wrong is just as broken.
    missing+=("mode 2750, owner islandr, group root on /etc/wireguard/islandr (it is $(stat -c '%a %U %G' /etc/wireguard/islandr))")
  fi
  systemctl cat "$SERVICE" 2>/dev/null | grep -q '^ReadWritePaths=.*/etc/wireguard/islandr' \
    || missing+=("ReadWritePaths=-/etc/wireguard/islandr in ${SERVICE}")
  [[ ${#missing[@]} -eq 0 ]] && return 0
  printf '\nNOTE: peers with a preshared key cannot be applied on this host.\n'
  printf '  An AppArmor profile lets wg read keys only under /etc/wireguard, and this\n'
  printf '  hub is missing:\n'
  printf '    - %s\n' "${missing[@]}"
  printf '  Peers without a preshared key are not affected. Setting it up takes a minute:\n'
  printf '  https://github.com/chriscohnen/islandr/blob/main/docs/install.md#preshared-keys-on-ubuntu-2604\n'
}

# Since 1.8.0 peer changes can go through /usr/local/libexec/islandr-wg, which
# checks every argument, instead of the sudoers line `wg set <iface> *`, which
# also lets the service point wg at any root-only key file (ADR-0011). An update
# touches nothing under /etc, so both directions need a word: a hub that still
# has the wide line, and one that no longer has it but now runs a version that
# needs it. $1 is the version now installed, empty after a rollback — the
# backup does not say which version it is.
check_wg_grant() {
  local version="${1#v}" sudoers=/etc/sudoers.d/islandr
  local wide='^[^#]*NOPASSWD: *[^ ]*/wg set [^ ]+ \*'
  [[ -f "$sudoers" ]] || return 0
  if [[ -n "$version" && "$(printf '%s\n' "$version" 1.8.0 | sort -V | head -1)" == 1.8.0 ]]; then
    grep -qE "$wide" "$sudoers" || return 0
    printf '\nNOTE: the sudo rights of the islandr user can be narrower on this host.\n'
    printf '  /etc/sudoers.d/islandr allows "wg set" with any arguments. Everything keeps\n'
    printf '  working as it is, but since 1.8.0 a helper can check them first. Switching\n'
    printf '  takes a minute:\n'
    printf '  https://github.com/chriscohnen/islandr/blob/main/docs/install.md#narrowing-the-wg-grant\n'
    return 0
  fi
  grep -qE "$wide" "$sudoers" && return 0
  grep -q '/islandr-wg set ' "$sudoers" || return 0
  printf '\nWARNING: a version older than 1.8.0 cannot change peers on this host.\n'
  printf '  /etc/sudoers.d/islandr only allows the helper islandr-wg, which 1.8.0 introduced.\n'
  printf '  If the version now installed is older, give it back its own line:\n'
  printf '  https://github.com/chriscohnen/islandr/blob/main/docs/install.md#narrowing-the-wg-grant\n'
}

# update.sh updates the binary, never itself — a copy kept in a home
# directory (the documented way to run it) drifts from the one each new
# release ships, silently missing whatever checks a newer copy learned.
# The fail-closed boot ruleset notice above has exactly this weakness: it
# only reaches whoever already fetches the current script, the group least
# likely to need telling (update-self-check, loop/TASK.md).
#
# Melden, nicht ersetzen — same line as the boot ruleset and the unit file.
# A script that overwrites itself mid-run is the opposite of predictable,
# and `set -euo pipefail` partway through a self-replace is a failure mode
# nobody wants to debug on a remote box.
#
# Silent on any network/compare failure, not just non-fatal: an update must
# never be held up — or even look held up — by this check succeeding or
# failing, the same rule check_boot_firewall already follows for its own
# systemctl probe.
check_self_update() {
  local remote_tmp
  remote_tmp=$(mktemp) || return 0
  # Fetched from the same DL_BASE as the binary itself — no separate
  # checksum asset to keep in sync, just hash what gets downloaded.
  curl -fsSL "${DL_BASE}/${TARGET}/update.sh" -o "$remote_tmp" 2>/dev/null || { rm -f "$remote_tmp"; return 0; }
  local remote_hash local_hash
  remote_hash=$(sha256sum "$remote_tmp" 2>/dev/null | awk '{print $1}')
  local_hash=$(sha256sum "$0" 2>/dev/null | awk '{print $1}')
  rm -f "$remote_tmp"
  [[ -n "$remote_hash" && -n "$local_hash" ]] || return 0
  if [[ "$remote_hash" != "$local_hash" ]]; then
    printf '\nNOTE: this update.sh differs from the %s release'"'"'s copy.\n' "$TARGET"
    printf '  You are running a local copy, which never updates itself. Fetch the\n'
    printf '  current one before your next update:\n'
    printf '  curl -fsSL -o update.sh %s/update.sh\n' "${DL_BASE}/${TARGET}"
  fi
}

# "Was it supposed to be running?" — is-active alone answers no for a service
# stuck in activating (auto-restart), i.e. exactly the crash loop an update is
# most often meant to fix. Such a service must be started again afterwards.
service_should_run() {
  local state
  state=$(systemctl is-active "$SERVICE" 2>/dev/null || true)
  [[ "$state" == "active" || "$state" == "activating" || "$state" == "failed" ]]
}

restart_count() {
  systemctl show -p NRestarts --value "$SERVICE" 2>/dev/null || echo 0
}

# Start, then watch. A unit can report "active" the instant it forks and die a
# second later; NRestarts moving proves that happened.
start_and_settle() {
  systemctl start "$SERVICE" || true
  local before after i
  before=$(restart_count)
  for ((i = 0; i < SETTLE_SECONDS; i++)); do
    sleep 1
    after=$(restart_count)
    if [[ "$after" != "$before" ]]; then return 1; fi
    systemctl is-active --quiet "$SERVICE" || return 1
  done
  return 0
}

# Everything a SIGKILL hides. The journal carries no stack trace for one, so
# the kernel log is the only place the reason exists.
diagnose() {
  printf '\nLast log lines:\n'
  journalctl -u "$SERVICE" -b --no-pager -n 40 | sed 's/^/  /' || true
  if journalctl -u "$SERVICE" -b --no-pager | grep -q "status=9/KILL"; then
    printf '\nThe process was SIGKILLed — Islandr never does that to itself.\n'
    if { dmesg 2>/dev/null; journalctl -k -b --no-pager 2>/dev/null; } \
         | grep -iE "oom-kill|out of memory|killed process" | grep -qi islandr; then
      printf 'The kernel OOM killer took it. Free memory on this host:\n'
      free -m | sed 's/^/  /'
    else
      printf 'No OOM entry found, but the kernel log may be restricted. Check:\n'
      printf '  sudo dmesg -T | grep -iE "oom|killed process"\n'
      printf '  sudo journalctl -k -b | grep -iE "oom|killed process"\n'
    fi
  fi
}

restore_backups() {
  if [[ -f "$PREV_BIN" ]]; then
    install -o islandr -g islandr -m 0755 "$PREV_BIN" "$INSTALL_BIN"
  fi
  if [[ -f "$PREV_DB" ]]; then
    # A newer schema left behind by the failed version's migration would make
    # the restored binary refuse to start, so the database goes back too.
    install -o islandr -g islandr -m 0600 "$PREV_DB" "$DB_PATH"
    rm -f "${DB_PATH}-wal" "${DB_PATH}-shm"
    # Restore the WAL alongside it, or leave none — a write-ahead log from the
    # failed version's schema next to the old database is worse than neither.
    if [[ -f "${PREV_DB}-wal" ]]; then
      install -o islandr -g islandr -m 0600 "${PREV_DB}-wal" "${DB_PATH}-wal"
    fi
  fi
}

# ── root check ────────────────────────────────────────────────────────────────
[[ $EUID -eq 0 ]] || die "run as root: sudo bash $0"

# ── explicit rollback ─────────────────────────────────────────────────────────
if [[ "${1:-}" == "--rollback" ]]; then
  [[ -f "$PREV_BIN" ]] || die "no backup at ${PREV_BIN} — nothing to roll back to"
  info "Stopping ${SERVICE} ..."
  systemctl stop "$SERVICE" 2>/dev/null || true
  restore_backups
  info "Previous binary and database restored."
  if start_and_settle; then
    printf '\nRolled back. %s is running the previous version.\n' "$SERVICE"
    check_wg_grant ""
    exit 0
  fi
  diagnose
  die "rolled back, but ${SERVICE} still does not start — this was already broken before the update"
fi

# ── detect architecture ───────────────────────────────────────────────────────
case "$(uname -m)" in
  x86_64)  ARCH=amd64 ;;
  aarch64) ARCH=arm64 ;;
  *)       die "unsupported architecture: $(uname -m)" ;;
esac

# ── resolve target version ────────────────────────────────────────────────────
# Pull tag_name out of an API response, with or without jq. The jq filter
# differs because /releases/latest returns one object and /releases an array.
tag_from() {
  local json="$1" filter="$2"
  if command -v jq &>/dev/null; then
    printf '%s' "$json" | jq -r "$filter"
  else
    printf '%s' "$json" | grep -m1 '"tag_name"' \
      | sed 's/.*"tag_name": *"\([^"]*\)".*/\1/'
  fi
}

github_api() {
  curl -fsSL \
    -H "Accept: application/vnd.github+json" \
    -H "X-GitHub-Api-Version: 2022-11-28" \
    "$1"
}

case "${1:-}" in
  --pre|--prerelease|--rc)
    info "Fetching the newest release, prereleases included ..."
    # /releases is newest-first and includes prereleases; /releases/latest never does.
    TARGET=$(tag_from "$(github_api "${API_BASE}/releases?per_page=1")" '.[0].tag_name')
    ;;
  "")
    info "Fetching the latest stable release ..."
    # /releases/latest is GitHub's own "newest non-draft, non-prerelease". It
    # 404s when only prereleases exist — a meaningful answer, not a transport
    # error, so it is reported as such rather than as a failed download.
    if JSON=$(github_api "${API_BASE}/releases/latest" 2>/dev/null); then
      TARGET=$(tag_from "$JSON" '.tag_name')
    else
      TARGET=""
    fi
    if [[ -z "$TARGET" || "$TARGET" == "null" ]]; then
      die "no stable release found (only prereleases so far?).
  Install a release candidate explicitly:  sudo bash $0 --pre
  or name a version:                       sudo bash $0 v0.19.0"
    fi
    ;;
  *)
    # normalise: strip leading v if present, then re-add — keeps both "v0.9.0" and "0.9.0" working
    TARGET="v${1#v}"
    ;;
esac

[[ -n "$TARGET" && "$TARGET" != "null" ]] \
  || die "could not read tag_name from the GitHub API response"

# ── show plan ─────────────────────────────────────────────────────────────────
ASSET="islandr-runner-linux-${ARCH}"

printf '\nIslandr updater\n'
printf '─────────────────────────────────────────\n'
info "Target version : ${TARGET}"
info "Architecture   : ${ARCH}"
info "Binary         : ${INSTALL_BIN}"
info "Service        : ${SERVICE}"
printf '\n'

check_self_update

# ── download ──────────────────────────────────────────────────────────────────
DL_URL="${DL_BASE}/${TARGET}/${ASSET}"
SHA_URL="${DL_URL}.sha256"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

info "Downloading ${TARGET}/${ASSET} ..."
curl -fSL --progress-bar "$DL_URL"  -o "${TMP}/${ASSET}" \
  || die "download failed — does ${TARGET} exist? Check: https://github.com/${REPO}/releases"
curl -fsSL "$SHA_URL" -o "${TMP}/${ASSET}.sha256" \
  || die "checksum file not found at ${SHA_URL}"

# ── verify checksum ───────────────────────────────────────────────────────────
info "Verifying checksum ..."
EXPECTED=$(awk '{print $1}' "${TMP}/${ASSET}.sha256")
ACTUAL=$(sha256sum "${TMP}/${ASSET}" | awk '{print $1}')
[[ "$EXPECTED" == "$ACTUAL" ]] \
  || die "checksum mismatch\n  expected: ${EXPECTED}\n  actual:   ${ACTUAL}"
info "Checksum OK (${ACTUAL:0:16}...)"

# ── stop ──────────────────────────────────────────────────────────────────────
SHOULD_RUN=false
if service_should_run; then
  SHOULD_RUN=true
  info "Stopping ${SERVICE} ..."
  systemctl stop "$SERVICE" 2>/dev/null || true
fi

# ── back up what a failed update would otherwise destroy ──────────────────────
if [[ -f "$INSTALL_BIN" ]]; then
  install -o islandr -g islandr -m 0755 "$INSTALL_BIN" "$PREV_BIN"
  info "Previous binary saved to ${PREV_BIN}"
else
  info "No binary at ${INSTALL_BIN} yet — nothing to back up."
fi

# The service is stopped by now, so there is no concurrent writer and a plain
# copy is as safe as SQLite's backup API. sqlite3 is still preferred when
# present: .backup consolidates any write-ahead log into one file, which makes
# the restore a single-file operation.
if [[ -f "$DB_PATH" ]]; then
  rm -f "$PREV_DB" "${PREV_DB}-wal" "${PREV_DB}-shm"
  if command -v sqlite3 &>/dev/null; then
    sqlite3 "$DB_PATH" ".backup '${PREV_DB}'" \
      || die "database backup failed — refusing to swap the binary"
  else
    cp -p "$DB_PATH" "$PREV_DB" \
      || die "database backup failed — refusing to swap the binary"
    # A process that was killed rather than shut down leaves its WAL behind,
    # and the database file alone would be missing whatever is still in it.
    [[ -f "${DB_PATH}-wal" ]] && cp -p "${DB_PATH}-wal" "${PREV_DB}-wal"
    [[ -f "${DB_PATH}-shm" ]] && cp -p "${DB_PATH}-shm" "${PREV_DB}-shm"
  fi
  chown islandr:islandr "$PREV_DB"; chmod 0600 "$PREV_DB"
  info "Database backed up to ${PREV_DB}"
fi

# ── swap binary ───────────────────────────────────────────────────────────────
install -o islandr -g islandr -m 0755 "${TMP}/${ASSET}" "$INSTALL_BIN"
info "Binary installed."

# ── licence notices ───────────────────────────────────────────────────────────
# The EUPL for Islandr and the third-party licences of what the binary carries,
# from the same release (ship-licence-notices). Releases before 1.3.0 have no
# such assets — a missing file is a warning, never a reason to stop an update
# or a rollback.
DOC_DIR=/usr/share/doc/islandr
install -d -m 0755 "$DOC_DIR"
for doc in LICENSE NOTICE THIRD-PARTY-NOTICES.txt; do
  if curl -fsSL "${DL_BASE}/${TARGET}/${doc}" -o "${TMP}/${doc}"; then
    install -m 0644 "${TMP}/${doc}" "${DOC_DIR}/${doc}"
  else
    printf '  Warning: %s not found in release %s — licence notices not updated.\n' "$doc" "$TARGET"
  fi
done
info "Licence notices in ${DOC_DIR}."

# ── start and watch ───────────────────────────────────────────────────────────
if ! $SHOULD_RUN; then
  printf '\nDone. Islandr %s installed. The service was not running, so it was not\n' "$TARGET"
  printf 'started: systemctl start %s\n' "$SERVICE"
  check_boot_firewall
  check_psk_dir
  check_sudo_rs
  check_wg_grant "$TARGET"
  exit 0
fi

info "Starting ${SERVICE} and watching it for ${SETTLE_SECONDS}s ..."
if start_and_settle; then
  printf '\nDone. Islandr %s is running.\n' "$TARGET"
  printf 'Previous version kept at %s — undo with: sudo bash %s --rollback\n' "$PREV_BIN" "$0"
  check_boot_firewall
  check_psk_dir
  check_sudo_rs
  check_wg_grant "$TARGET"
  exit 0
fi

printf '\n%s did not stay up on %s.\n' "$SERVICE" "$TARGET"
diagnose

printf '\nRolling back to the previous version ...\n'
systemctl stop "$SERVICE" 2>/dev/null || true
restore_backups
if start_and_settle; then
  printf '\nRolled back. The previous version is running again; %s was NOT applied.\n' "$TARGET"
  printf 'The failed binary is gone; re-download it to investigate.\n'
  check_wg_grant ""
  exit 1
fi
diagnose
die "${TARGET} failed AND the rollback did not come up either — the hub is down.
  Binary backup:   ${PREV_BIN}
  Database backup: ${PREV_DB}
  Both have been restored already; the problem is not the Islandr version."
