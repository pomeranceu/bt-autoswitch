# bt-autoswitch: handoff over Bluetooth LE

## Intent

Headphones without preemption (Galaxy Buds2 Pro) stay with whoever holds them, so the playing
device cannot simply take them. Devices (Linux PC, Samsung phone, later tablet) tell each other
over BLE "I am playing, let the headphones go"; the holder releases, the player connects.
The user handed all how-it-gets-made calls to Claude.

## Goals

- Works without Wi-Fi or a shared network; only devices near the user take part.
- Last device to start playing wins. A call (microphone in use) is never interrupted.
- The PC part keeps working alone, as before, when no other device runs the app.

## Non-goals

- Relaying audio between devices. macOS / Windows handoff (later).

## Anti-goals

- A stranger nearby must not be able to take the headphones: every message is signed.

## Approaches

- **BLE broadcast (picked).** Each device advertises a signed "want" while it plays without the
  headphones and scans for others. No connection or pairing between devices; works next to
  an A2DP link.
- Wi-Fi / LAN messages. Needs a shared network; rejected by the user's idea.
- BLE GATT connection between devices. Needs pairing and connection management for no gain.

## Protocol

Manufacturer data, company ID 0xFFFF (reserved for testing), 22 bytes, big-endian:

| bytes | field |
|-------|-------|
| 0     | 0x42 ('B') |
| 1     | 0x11: version 1, type WANT |
| 2-5   | sender id, random per run |
| 6-9   | now, Unix seconds |
| 10-13 | since: Unix seconds when the sender started playing |
| 14-21 | first 8 bytes of HMAC-SHA256(key, bytes 0-13) |

key = SHA-256("bt-autoswitch v1:" + pairing code, upper-case, letters and digits only).
A receiver accepts a message whose MAC matches, whose `now` is within 60 s of its own clock
and which it has not seen before (sender, now). The sender refreshes `now` every 5 s.

## Behaviour

- Want = playing for 2 s, headphones not connected here, not taken over during this playback.
  While wanting: advertise, and try to connect every 5 s for 30 s, then every 30 s.
- On a fresh WANT while holding the headphones and not in a call: release if not playing, or
  if the sender started playing later than this device. Releasing while playing means
  "taken over": no grabbing back until playback here stops and starts again.
- PC: as before, releases after 30 s of silence. Phone: keeps them when idle (home device).

## Pairing

The PC makes a 16-character code (`bt-autoswitch --code`, printed by the installer); the user
types it into the phone app once. All devices share it.

## Calls made by Claude

- Linux: same Python service; BLE via BlueZ D-Bus (`dbus-python`, GLib loop). Without a code
  or without `dbus-python` it runs as before.
- Android: Java app, no libraries; foreground service polls `AudioManager.isMusicActive()`
  every second; connects with the hidden `BluetoothDevice.connect()` after the user approves
  a companion-device association (the spike showed it returns success then).
- APK signed with one fixed key kept in GitHub secrets, so updates install over the old app.

## Risks

- BLE scanning while streaming A2DP may cause audio dropouts on some adapters.
- Untested: whether the phone actually connects once the PC lets the Buds go.
