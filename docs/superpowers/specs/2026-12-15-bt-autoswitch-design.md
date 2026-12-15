# bt-autoswitch: design

## Intent

The headphones (CMF Headphone Pro) should follow the audio: whichever computer starts playing
takes them, without manual reconnecting. Samsung's Galaxy Auto Switch does this for Galaxy Buds
only; nothing does it across Linux, macOS, Windows and Android.

## Goals

- Linux, macOS and Windows behave the same: audio starts and the headphones are not connected,
  so connect them; after 30 s of silence, disconnect so they can go back to the phone.
- Invisible: no window, no tray icon. Starts by itself at login. Findable only in the
  task manager / service list.
- Download and run: one install step per OS, from this repository.
- The Mac dual-boots Linux and macOS; it must work in either, without re-pairing.

## Non-goals

- Android (Samsung phone and tablet): ordinary apps may not connect Bluetooth audio in the
  background. The headphones' Dual Connection (Nothing X app) covers the phone.
- A UI, a tray icon, an account, a cloud service.

## Anti-goals

- Fighting the user: it must not grab the headphones from a call on another device, and must
  do nothing (no error spam) when the headphones are out of range.

## Constraints

- The headphones hold one link key per host address. Linux and macOS on the Mac share the
  Bluetooth address, so both OSes need the same key (one-time manual sync, documented in README).
- Windows has no official API to connect Bluetooth audio from a program. The Windows part is
  the riskiest and may turn out unreliable.

## Approaches

- **A. Grab and release on each computer (picked).** A small background program per OS. The
  headphones' preemption hands them to whoever connects. No network.
- B. As A, plus computers telling each other over the LAN to release. Little gain: preemption
  already does it. Kept as a later option if A proves unreliable.
- C. Manual "connect here" shortcut. Reliable but not automatic.

## Decided

- Order: Linux first (testable now), then macOS, then Windows.
- Settings: headphone address and the silence timeout, in a small text file.

## Left to the builder (Claude's calls)

- Linux: Python, systemd user service, audio state from PipeWire, connect via BlueZ.
- macOS: Swift, LaunchAgent, IOBluetooth + CoreAudio.
- Windows: C#, started at login.
