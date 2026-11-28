#!/usr/bin/env bash
# Install / uninstall the ewallet-lab auto tunnel (LaunchDaemon) for Kiri k8s.
#   sudo ./install.sh            install + start
#   sudo ./install.sh uninstall  stop + remove
#   ./install.sh status          show state (no sudo needed)
set -euo pipefail

LABEL="dev.ewallet-lab.tunnel"
DEST="/Library/LaunchDaemons/${LABEL}.plist"
HERE="$(cd "$(dirname "$0")" && pwd)"
LOG="/var/log/ewallet-lab-tunnel.log"

status() {
  if launchctl print "system/${LABEL}" >/dev/null 2>&1; then
    echo "daemon: loaded"
    launchctl print "system/${LABEL}" | grep -E "state =|pid =|last exit code" || true
  else
    echo "daemon: not loaded"
  fi
  code=$(curl -sk -o /dev/null -w '%{http_code}' https://shell.ewallet-lab.local/ || true)
  echo "https://shell.ewallet-lab.local -> HTTP ${code:-000}"
}

case "${1:-install}" in
  status) status; exit 0 ;;
  uninstall)
    [[ $EUID -eq 0 ]] || { echo "run with sudo" >&2; exit 1; }
    launchctl bootout "system/${LABEL}" 2>/dev/null || true
    rm -f "$DEST"
    echo "removed ${LABEL}"
    exit 0 ;;
  install) ;;
  *) echo "usage: sudo $0 [install|uninstall] | $0 status" >&2; exit 2 ;;
esac

[[ $EUID -eq 0 ]] || { echo "run with sudo: sudo $0" >&2; exit 1; }
USER_HOME=$(dscl . -read "/Users/${SUDO_USER:-$USER}" NFSHomeDirectory | awk '{print $2}')
KUBECONFIG_PATH="${USER_HOME}/.kube/config"
[[ -f "$KUBECONFIG_PATH" ]] || { echo "kubeconfig not found: $KUBECONFIG_PATH" >&2; exit 1; }
command -v /usr/local/bin/kubectl >/dev/null || { echo "kubectl not at /usr/local/bin/kubectl" >&2; exit 1; }

# Stop any manual tunnel that already holds 443/80, or the daemon can't bind.
# (also the `while true; do kubectl … port-forward …` respawn loop from the README, first)
pkill -f "while true; do kubectl.*port-forward svc/ingress-nginx-controller" 2>/dev/null || true
pkill -f "port-forward svc/ingress-nginx-controller 443:443" 2>/dev/null || true
sleep 1

# /etc/hosts: give every lab host an IPv6 loopback entry too. Without an AAAA answer in
# /etc/hosts, macOS asks mDNS for *.local and each request stalls ~5 s before IPv4.
# Managed block between markers; IPv4 lines elsewhere in the file are left untouched.
HOSTS_LIST="shell api mfe-auth mfe-wallet mfe-topup mfe-transfer mfe-bill-payment docs"
BEGIN="# >>> ewallet-lab (managed by kiri-tunnel/install.sh)"
END="# <<< ewallet-lab"
cp /etc/hosts "/etc/hosts.bak.ewallet-lab"
awk -v b="$BEGIN" -v e="$END" '$0==b{skip=1;next} $0==e{skip=0;next} !skip' /etc/hosts > /tmp/hosts.ewallet.$$
{
  echo "$BEGIN"
  for h in $HOSTS_LIST; do
    grep -qE "^[[:space:]]*127\.0\.0\.1[[:space:]].*\b${h}\.ewallet-lab\.local\b" /tmp/hosts.ewallet.$$ \
      || echo "127.0.0.1 ${h}.ewallet-lab.local"
    echo "::1 ${h}.ewallet-lab.local"
  done
  echo "$END"
} >> /tmp/hosts.ewallet.$$
cat /tmp/hosts.ewallet.$$ > /etc/hosts
rm -f /tmp/hosts.ewallet.$$
dscacheutil -flushcache; killall -HUP mDNSResponder 2>/dev/null || true
echo "/etc/hosts updated (backup: /etc/hosts.bak.ewallet-lab)"

sed "s#__KUBECONFIG__#${KUBECONFIG_PATH}#" "$HERE/${LABEL}.plist" > "$DEST"
chown root:wheel "$DEST"
chmod 644 "$DEST"
touch "$LOG"

launchctl bootout "system/${LABEL}" 2>/dev/null || true
launchctl bootstrap system "$DEST"
launchctl enable "system/${LABEL}"
sleep 3
status
echo "log: $LOG"
