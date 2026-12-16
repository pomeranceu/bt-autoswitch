#!/usr/bin/env bash
# Install bt-autoswitch for the current user, or remove it.
#   install.sh [AA:BB:CC:DD:EE:FF]   install; asks which headphones if no address is given
#   install.sh --uninstall           remove; keeps the settings file
set -euo pipefail

RAW=https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/linux
CFG_HOME=${XDG_CONFIG_HOME:-$HOME/.config}
BIN=$HOME/.local/bin/bt-autoswitch
UNIT=$CFG_HOME/systemd/user/bt-autoswitch.service
CONF=$CFG_HOME/bt-autoswitch/config.toml

if [[ ${1:-} == --uninstall ]]; then
  systemctl --user disable --now bt-autoswitch 2>/dev/null || true
  rm -f "$BIN" "$UNIT"
  systemctl --user daemon-reload
  echo "bt-autoswitch removed. Settings kept in $CONF"
  exit 0
fi

for c in python3 pactl bluetoothctl systemctl; do
  command -v "$c" >/dev/null || { echo "Missing program: $c" >&2; exit 1; }
done
python3 -c 'import tomllib' 2>/dev/null || { echo "Needs Python 3.11 or newer" >&2; exit 1; }

# put <file> at <dest>: from this script's folder when run from a clone, else from GitHub
place() {
  # under `curl | bash` BASH_SOURCE is "bash", not a file: never pick up files from the cwd
  if [[ -f ${BASH_SOURCE[0]:-} && -f $(dirname "${BASH_SOURCE[0]}")/$1 ]]; then
    install -Dm"$3" "$(dirname "${BASH_SOURCE[0]}")/$1" "$2"
  else
    curl -fsSL "$RAW/$1" | install -Dm"$3" /dev/stdin "$2"
  fi
}
place bt_autoswitch.py "$BIN" 755
place bt-autoswitch.service "$UNIT" 644

if [[ ! -e $CONF ]]; then
  addr=${1:-}
  if [[ -z $addr ]]; then
    mapfile -t devs < <(bluetoothctl devices Paired)
    (( ${#devs[@]} )) || { echo "No paired Bluetooth devices. Pair the headphones first, then run this again." >&2; exit 1; }
    for i in "${!devs[@]}"; do echo "$((i + 1))) ${devs[i]#Device }"; done
    read -rp "Which headphones (number)? " n </dev/tty
    [[ $n =~ ^[0-9]+$ ]] && (( n >= 1 && n <= ${#devs[@]} )) || { echo "Not a number from the list" >&2; exit 1; }
    addr=$(awk '{print $2}' <<<"${devs[n - 1]}")
  fi
  [[ $addr =~ ^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$ ]] || { echo "Not a Bluetooth address: $addr" >&2; exit 1; }
  mkdir -p "$(dirname "$CONF")"
  printf 'address = "%s"\n' "${addr^^}" >"$CONF"
fi

if ! grep -q '^code *=' "$CONF"; then
  read -rp "Code from your other device (Enter to make a new one): " c </dev/tty || c=
  [[ -n $c ]] && printf 'code = "%s"\n' "$(tr a-z A-Z <<<"$c")" >>"$CONF"
fi
code=$("$BIN" --code)  # before the restart, so the service starts with it
systemctl --user daemon-reload
systemctl --user enable --now bt-autoswitch
systemctl --user restart bt-autoswitch  # pick up a new version on reinstall
echo "bt-autoswitch is running. Settings: $CONF"
python3 -c 'import dbus, gi' 2>/dev/null \
  || echo "Handoff to the phone app needs python3-dbus and python3-gobject (install them, then run this again)."
echo "Code for the phone app: $code"
