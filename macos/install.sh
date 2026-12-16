#!/usr/bin/env bash
# Install bt-autoswitch for macOS for the current user, or remove it.
#   install.sh [AA:BB:CC:DD:EE:FF]   install; asks which headphones if no address is given
#   install.sh --uninstall           remove; keeps the settings file
set -euo pipefail

ZIP=https://github.com/pomeranceu/bt-autoswitch/releases/download/macos/BTAutoSwitch.zip
APP=$HOME/Applications/BTAutoSwitch.app
BIN=$APP/Contents/MacOS/BTAutoSwitch
AGENT=$HOME/Library/LaunchAgents/cz.btautoswitch.plist
CONF=$HOME/.config/bt-autoswitch/config.toml
LOG=$HOME/Library/Logs/bt-autoswitch.log

launchctl bootout "gui/$(id -u)" "$AGENT" 2>/dev/null || true
if [[ ${1:-} == --uninstall ]]; then
  rm -rf "$APP" "$AGENT"
  echo "bt-autoswitch removed. Settings kept in $CONF"
  exit 0
fi

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl -fsSL "$ZIP" -o "$tmp/app.zip"
mkdir -p "$HOME/Applications"
rm -rf "$APP"
ditto -x -k "$tmp/app.zip" "$HOME/Applications"

if [[ ! -e $CONF ]]; then
  addr=${1:-}
  if [[ -z $addr ]]; then
    devs=()
    while IFS= read -r line; do devs+=("$line"); done < <("$BIN" --list)
    (( ${#devs[@]} )) || { echo "No paired Bluetooth devices. Pair the headphones first, then run this again." >&2; exit 1; }
    for i in "${!devs[@]}"; do echo "$((i + 1))) ${devs[i]}"; done
    read -rp "Which headphones (number)? " n </dev/tty
    [[ $n =~ ^[0-9]+$ ]] && (( n >= 1 && n <= ${#devs[@]} )) || { echo "Not a number from the list" >&2; exit 1; }
    addr=${devs[n - 1]%% *}
  fi
  [[ $addr =~ ^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$ ]] || { echo "Not a Bluetooth address: $addr" >&2; exit 1; }
  mkdir -p "$(dirname "$CONF")"
  printf 'address = "%s"\n' "$(tr a-f A-F <<<"$addr")" >"$CONF"
fi
if ! grep -q '^code *=' "$CONF"; then
  read -rp "Code from your other device (Enter to make a new one): " c </dev/tty || c=
  [[ -n $c ]] && printf 'code = "%s"\n' "$(tr a-z A-Z <<<"$c")" >>"$CONF"
fi
code=$("$BIN" --code)

mkdir -p "$(dirname "$AGENT")"
cat >"$AGENT" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>cz.btautoswitch</string>
  <key>ProgramArguments</key><array><string>$BIN</string></array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardErrorPath</key><string>$LOG</string>
</dict>
</plist>
PLIST
launchctl bootstrap "gui/$(id -u)" "$AGENT"
echo "bt-autoswitch is running. Settings: $CONF  Log: $LOG"
echo "If macOS asks whether BTAutoSwitch may use Bluetooth, allow it."
echo "Code for the phone app: $code"
