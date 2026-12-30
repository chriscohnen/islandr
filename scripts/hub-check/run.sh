#!/usr/bin/env bash
#
# Checks a released Islandr binary on a real hub in a container: quick saves,
# withdrawn access with SSH sessions open, firewall rules changed by hand, and
# what a device is given for the addresses it has. With "restore" it checks the
# backup instead: a hub is backed up to a bucket, lost, and set up again.
#
#   scripts/hub-check/run.sh v1.8.0-rc.2           download that release and check it
#   scripts/hub-check/run.sh path/to/a/runner      check a local Linux binary
#   scripts/hub-check/run.sh v1.8.0-rc.2 restore   check backup and restore
#
# The hub runs the way setup-hub.sh installs it: as the user islandr, with sudo
# for nft and wg only. ISLANDR_WG_HELPER=1 uses the helper and its narrower grant
# (1.8.0 and later). ISLANDR_TUNNEL=ipv6 runs everything through a tunnel without
# IPv4 (1.9.0 and later). Needs Docker; takes about a minute per run.
set -euo pipefail
cd "$(dirname "$0")"
what="${1:?usage: run.sh <release tag | path to a Linux runner> [restore]}"
target="${2:-hub}"
[[ "$target" == hub || "$target" == restore ]] || { echo "unknown check: $target" >&2; exit 2; }
arch="$(docker version --format '{{.Server.Arch}}')"
dir="$(mktemp -d)"; trap 'rm -r "$dir"' EXIT
if [[ -f "$OLDPWD/$what" ]]; then cp "$OLDPWD/$what" "$dir/islandr"
elif [[ -f "$what" ]]; then cp "$what" "$dir/islandr"
else
  base="https://github.com/chriscohnen/islandr/releases/download/$what/islandr-runner-linux-$arch"
  curl -fsSL "$base" -o "$dir/islandr-runner-linux-$arch"
  curl -fsSL "$base.sha256" -o "$dir/sum"
  (cd "$dir" && { sha256sum -c sum 2>/dev/null || shasum -a 256 -c sum; })
  mv "$dir/islandr-runner-linux-$arch" "$dir/islandr"
fi
cp ../../docs/install/islandr-wg "$dir/islandr-wg"
docker build -q --target "$target" -t "islandr-$target-check" . >/dev/null
docker run --rm --privileged -e ISLANDR_WG_HELPER="${ISLANDR_WG_HELPER:-}" -e ISLANDR_TUNNEL="${ISLANDR_TUNNEL:-}" -v "$dir:/in:ro" "islandr-$target-check"
