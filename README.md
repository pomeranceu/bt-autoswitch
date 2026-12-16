# bt-autoswitch

Bluetooth headphones follow the audio: the computer that starts playing connects them, and
after 30 s of silence lets them go back to your phone. Runs invisibly in the background.

Status: Linux tested. Android, macOS and Windows built and unit-tested, not yet tried on hardware.

## Linux

Needs PipeWire (`pactl`), BlueZ (`bluetoothctl`), systemd and Python 3.11+. Pair the
headphones once in your Bluetooth settings, then:

```
curl -fsSL https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/linux/install.sh | bash
```

It lists your paired devices and asks which are the headphones. Run the same command again
to update.

Remove:

```
curl -fsSL https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/linux/install.sh | bash -s -- --uninstall
```

Log: `journalctl --user -u bt-autoswitch`

### Settings

`~/.config/bt-autoswitch/config.toml`, then `systemctl --user restart bt-autoswitch`:

```toml
address = "2C:BE:EE:A2:62:20"  # the headphones
idle_seconds = 30              # silence before letting them go
min_play_seconds = 2           # shorter sounds (notifications) do not grab them
```

### How it behaves

- Audio plays for 2 s here and the headphones are not connected: connect them.
- 30 s of silence while connected: disconnect them.
- Another device takes them while this one plays: no grabbing back until audio here stops
  and starts again.
- Headphones out of range or busy in a call: retry at most every 30 s.
- Visualizers (`cava`) and EasyEffects do not count as playing.
- It sees that an app holds an open audio stream, not whether it is audible: an app that
  keeps a silent stream open (some games, voice chat) counts as playing.

## macOS

Pair the headphones once in System Settings > Bluetooth, then in Terminal:

```
curl -fsSL https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/macos/install.sh | bash
```

Allow Bluetooth when macOS asks. Remove: the same command with `bash -s -- --uninstall`.
Log: `~/Library/Logs/bt-autoswitch.log`. Settings: `~/.config/bt-autoswitch/config.toml`.

## Windows

Pair the headphones once in Settings > Bluetooth, then in PowerShell:

```
irm https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/windows/install.ps1 | iex
```

Remove: `& ([scriptblock]::Create((irm https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/windows/install.ps1))) -Uninstall`.
Log: `%LOCALAPPDATA%\bt-autoswitch\log.txt`. Settings: `%USERPROFILE%\.config\bt-autoswitch\config.toml`.
Windows has no public API to connect Bluetooth audio; this uses the Bluetooth audio
driver's reconnect command, as other tools do.

## Phone (Android)

For headphones that stay with one device (Galaxy Buds), the computer and the phone tell each
other over Bluetooth LE who is playing, and the holder lets the headphones go. No Wi-Fi needed.

1. Install a computer part above. It prints a code like `ABCD-EFGH-JKLM-NPQR`; use the same
   code on every device (put `code = "..."` in each computer's settings file).
2. On the phone, install `bt-autoswitch.apk` from
   [Releases](https://github.com/pomeranceu/bt-autoswitch/releases/tag/android).
3. Open it, allow what it asks, tap your headphones, type the code.

The last device to start playing gets the headphones; a call is never interrupted. The phone
keeps them when nothing plays. Every message is signed with the code, so other people's
devices cannot take them.

On Linux, with the code set, the headphones stay blocked in BlueZ while this computer does
not want them. Otherwise BlueZ and the headphones keep reconnecting them to the computer
while the phone takes them back. Stopping the service unblocks them.

## Dual boot (Linux and macOS on one Mac)

Both systems share the Mac's Bluetooth address, but each keeps its own pairing key. Pairing
in one breaks the other. To use the headphones in both, give Linux the key macOS made:

1. In macOS, pair the headphones.
2. Read the link key. Recent macOS: Keychain Access → System, find the entry for the
   headphones' address, Show password. Older macOS:
   `sudo defaults read /private/var/root/Library/Preferences/com.apple.bluetoothd.plist LinkKeys`.
3. In Linux, put it in `/var/lib/bluetooth/<Mac address>/<headphones address>/info`:
   ```
   [LinkKey]
   Key=<32 hex characters, uppercase>
   ```
   then `sudo systemctl restart bluetooth`. If they still do not connect, the key may be in
   reverse byte order: reverse it two characters at a time and try again.

These steps are not yet tested on every macOS version.

## Design

[docs/superpowers/specs/2026-12-15-bt-autoswitch-design.md](docs/superpowers/specs/2026-12-15-bt-autoswitch-design.md)
