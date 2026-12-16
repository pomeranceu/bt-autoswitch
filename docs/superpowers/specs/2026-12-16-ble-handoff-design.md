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

## Protocol (version 2)

16 bytes, big-endian, so the message fits one 128-bit service UUID: macOS can advertise only
a name and service UUIDs. Linux, Android and macOS advertise it as that UUID (bytes in the
order of its written form). Windows advertises it as manufacturer data under company ID
0xFFFF (reserved for testing). Every device listens for both.

| bytes | field |
|-------|-------|
| 0     | 0xB2: protocol version 2, type WANT |
| 1-2   | sender id, random per run |
| 3-6   | now, Unix seconds |
| 7-8   | age: now minus when the sender started playing, seconds, capped at 65535 |
| 9-15  | first 7 bytes of HMAC-SHA256(key, bytes 0-8) |

key = SHA-256("bt-autoswitch v1:" + pairing code, upper-case, letters and digits only).
A receiver accepts a message whose MAC matches, whose `now` is within 60 s of its own clock
and which it has not seen before (sender, now). The sender refreshes `now` every 5 s.
Test vector (all four implementations check it): code `ABCD-EFGH-JKLM-NPQR`, sender 0x0102,
now 1800000000, started 1799999990 -> `b201026b49d200000a0409eee0a70186`.

## Behaviour

- Want = playing for 2 s, headphones not connected here, not taken over during this playback.
  While wanting: advertise, and try to connect every 2 s for 30 s, then every 30 s.
- On a fresh WANT while holding the headphones and not in a call: release if not playing, or
  if the sender started playing later than this device. Releasing while playing means
  "taken over": no grabbing back until playback here stops and starts again.
- A device releases for a peer at most once a minute: the Samsung phone took the Buds straight
  back after each release and the PC asked again, a connect/disconnect loop.
- PC: as before, releases after 30 s of silence. Phone: keeps them when idle (home device).
- Linux: with a code set, the headphones stay blocked in BlueZ unless the PC wants them.
  BlueZ's ReconnectAttempts and the Buds kept pulling them back to the PC otherwise.

## Pairing

The PC makes a 16-character code (`bt-autoswitch --code`, printed by the installer); the user
types it into the phone app once. All devices share it.

## Calls made by Claude

- macOS: Swift agent in an app bundle (Bluetooth permission), LaunchAgent; CoreAudio
  "device running somewhere", IOBluetooth open/closeConnection, CoreBluetooth.
- Windows: C# (.NET 8, self-contained exe), Run key at login; WASAPI session state; WinRT BLE;
  the Bluetooth audio driver's one-shot reconnect/disconnect (KSPROPSETID_BtAudio).
- Linux: same Python service; BLE via BlueZ D-Bus (`dbus-python`, GLib loop). Without a code
  or without `dbus-python` it runs as before.
- Android: Java app, no libraries; foreground service polls `AudioManager.isMusicActive()`
  every second; connects with the hidden `BluetoothDevice.connect()` after the user approves
  a companion-device association (the spike showed it returns success then).
- APK signed with one fixed key kept in GitHub secrets, so updates install over the old app.

## Risks

- BLE scanning while streaming A2DP may cause audio dropouts on some adapters.
- Untested: whether the phone actually connects once the PC lets the Buds go.
