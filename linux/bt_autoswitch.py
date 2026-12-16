#!/usr/bin/env python3
"""bt-autoswitch for Linux: connect the headphones when this computer plays audio,
disconnect them after a stretch of silence so another device can take them.
With a pairing code it also tells nearby devices over Bluetooth LE when it wants the
headphones, and lets them go when another device asks (see docs/.../ble-handoff-design.md)."""
import hashlib
import hmac
import json
import os
import secrets
import signal
import struct
import subprocess
import sys
import time
import tomllib
from dataclasses import dataclass, replace
from pathlib import Path
from uuid import UUID

EASYEFFECTS = "com.github.wwmm.easyeffects"
COMPANY = 0xFFFF  # Bluetooth company ID reserved for testing; Windows sends the message here
MAGIC = 0xB2  # first byte of a WANT, protocol version 2
CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # no 0/O, 1/I
MAX_SKEW = 60  # seconds a message may differ from our clock
ADVERTISE_EVERY = 5
RELEASE_EVERY = 60  # a phone that takes the headphones straight back must not start a loop


@dataclass
class Config:
    address: str
    idle_seconds: float = 30
    min_play_seconds: float = 2
    retry_seconds: float = 30
    key: bytes | None = None  # shared with the other devices; enables BLE handoff


@dataclass
class State:
    active_since: float | None = None
    idle_since: float | None = None
    retry_at: float = 0
    suppressed: bool = False  # someone else took the headphones while we played
    was_connected: bool = False
    expect_disconnect: bool = False  # the last disconnect was ours
    play_wall: float | None = None  # wall-clock start of the current playback, compared with peers
    released_at: float = float("-inf")  # last release for a peer


def _counts(s: dict) -> bool:
    return not s.get("corked") and s.get("properties", {}).get("application.id") != EASYEFFECTS


def mic_in_use(source_outputs: list[dict]) -> bool:
    """A real microphone is recorded: treated as a call."""
    # monitor capture (visualizers like cava) is not a call
    return any(_counts(s) and s.get("properties", {}).get("stream.capture.sink") != "true" for s in source_outputs)


def audio_active(sink_inputs: list[dict], source_outputs: list[dict]) -> bool:
    """True if an app plays sound, or records a real microphone (a call).
    Uncorked means the app has a running stream, not that it is audible."""
    return any(_counts(s) for s in sink_inputs) or mic_in_use(source_outputs)


def wants(state: State, active: bool, connected: bool, now: float, cfg: Config) -> bool:
    """Playing long enough without the headphones, and not taken over: ask the others for them."""
    return (active and not connected and not state.suppressed and state.active_since is not None
            and now - state.active_since >= cfg.min_play_seconds)


def step(state: State, active: bool, connected: bool, now: float, cfg: Config,
         wall: float = 0, peer_since: float | None = None, in_call: bool = False) -> tuple[State, str | None]:
    """One tick. peer_since: a fresh WANT from another device arrived; it started playing then."""
    s = replace(state)
    if active:
        s.idle_since = None
        if s.active_since is None:
            s.active_since = now
            s.play_wall = wall
    else:
        s.active_since = None
        s.play_wall = None
        if s.idle_since is None:
            s.idle_since = now
        # a track gap or one failed read is not "stopped": require real silence
        if now - s.idle_since >= cfg.min_play_seconds:
            s.suppressed = False

    if s.was_connected and not connected and active and not s.expect_disconnect:
        s.suppressed = True
    if connected and not s.was_connected and not active:
        s.idle_since = now  # connected by hand or by the headphones: give it a full idle period
    s.expect_disconnect = False  # only the sample right after our disconnect can be ours
    s.was_connected = connected

    action = None
    if (peer_since is not None and connected and not in_call and now - s.released_at >= RELEASE_EVERY
            and (not active or peer_since > s.play_wall)):
        # last to start playing wins
        action = "disconnect"
        s.expect_disconnect = True
        s.suppressed = active
        s.idle_since = now
        s.released_at = now
    elif (active and not connected and not s.suppressed
            and now - s.active_since >= cfg.min_play_seconds and now >= s.retry_at):
        action = "connect"
        # a peer may be letting them go right now: retry soon at first
        fast = cfg.key is not None and now - s.active_since < 30
        s.retry_at = now + (2 if fast else cfg.retry_seconds)
    elif connected and not active and now - s.idle_since >= cfg.idle_seconds:
        action = "disconnect"
        s.expect_disconnect = True
        s.idle_since = now  # if it fails, retry after another idle period
    return s, action


def hold(action: str | None, wanted: bool, connected: bool, blocked: bool) -> list[str]:
    """bluetoothctl commands that keep the headphones blocked here unless this computer wants them."""
    if action == "disconnect":
        return ["block"]  # disconnects too, and nothing reconnects them behind our back
    if action == "connect" or wanted:
        return (["unblock"] if blocked else []) + ([action] if action else [])
    if not connected and not blocked:
        return ["block"]
    return [action] if action else []


def key_from_code(code: str) -> bytes:
    norm = "".join(c for c in code.upper() if c.isascii() and c.isalnum())
    return hashlib.sha256(b"bt-autoswitch v1:" + norm.encode()).digest()


def new_code() -> str:
    return "-".join("".join(secrets.choice(CODE_ALPHABET) for _ in range(4)) for _ in range(4))


def pack_want(key: bytes, sender: int, now: float, since: float) -> bytes:
    """16 bytes, so it fits one 128-bit service UUID: all macOS can advertise."""
    age = min(max(int(now) - int(since), 0), 0xFFFF)
    body = struct.pack(">BHIH", MAGIC, sender & 0xFFFF, int(now), age)
    return body + hmac.new(key, body, hashlib.sha256).digest()[:7]


def parse_want(key: bytes, data: bytes) -> tuple[int, int, int] | None:
    """(sender, now, since) of a genuine WANT, else None."""
    if len(data) != 16 or data[0] != MAGIC:
        return None
    if not hmac.compare_digest(hmac.new(key, data[:9], hashlib.sha256).digest()[:7], data[9:]):
        return None
    _, sender, now, age = struct.unpack(">BHIH", data[:9])
    return sender, now, now - age


class Inbox:
    """Collects fresh, genuine WANTs from other devices between ticks."""

    def __init__(self, key: bytes, me: int):
        self.key, self.me = key, me
        self.seen: dict[tuple[int, int], float] = {}
        self.pending: float | None = None

    def add(self, data: bytes, wall: float | None = None) -> None:
        wall = time.time() if wall is None else wall
        msg = parse_want(self.key, data)
        if msg is None:
            return
        sender, sent, since = msg
        # a replayed or stale message must not take the headphones
        if sender == self.me or abs(wall - sent) > MAX_SKEW or (sender, sent) in self.seen:
            return
        self.seen = {k: t for k, t in self.seen.items() if wall - t < 2 * MAX_SKEW}
        self.seen[(sender, sent)] = wall
        self.pending = since if self.pending is None else max(self.pending, since)

    def pop(self) -> float | None:
        p, self.pending = self.pending, None
        return p


def load_config(path: Path) -> Config:
    try:
        data = tomllib.loads(path.read_text())
        return Config(address=data["address"],
                      idle_seconds=data.get("idle_seconds", 30),
                      min_play_seconds=data.get("min_play_seconds", 2),
                      key=key_from_code(data["code"]) if data.get("code") else None)
    except (OSError, KeyError, tomllib.TOMLDecodeError) as e:
        sys.exit(f"bt-autoswitch: {path}: needs a line like address = \"AA:BB:CC:DD:EE:FF\" ({e!r})")


def _run(*cmd: str, timeout: float = 5) -> str:
    # bluetoothctl can hang on an unknown device: the timeout ends it
    return subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, text=True,
                          timeout=timeout, check=True).stdout


def read_streams() -> tuple[list[dict], list[dict]]:
    try:
        return (json.loads(_run("pactl", "-f", "json", "list", "sink-inputs")),
                json.loads(_run("pactl", "-f", "json", "list", "source-outputs")))
    except (OSError, subprocess.SubprocessError, ValueError):
        return [], []  # PipeWire restarting: treat as silence


def device_state(address: str) -> tuple[bool, bool]:
    """(connected, blocked)."""
    try:
        out = _run("bluetoothctl", "info", address)
    except (OSError, subprocess.SubprocessError):
        return False, False
    return "Connected: yes" in out, "Blocked: yes" in out


def is_connected(address: str) -> bool:
    return device_state(address)[0]


def bluetooth(action: str, address: str) -> None:
    try:
        _run("bluetoothctl", action, address, timeout=15)
        print(f"{action} {address}: ok", flush=True)
    except (OSError, subprocess.SubprocessError) as e:
        print(f"{action} {address}: failed ({type(e).__name__})", flush=True)


def ensure_code(path: Path) -> str:
    """The pairing code from the settings file; makes and saves one if there is none."""
    text = path.read_text()
    code = tomllib.loads(text).get("code")
    if not code:
        code = new_code()
        path.write_text(text.rstrip("\n") + f'\ncode = "{code}"  # type this into the phone app\n')
    return code


def start_radio(on_data):
    """Scan for other devices' messages (calls on_data(bytes)); return advertise(payload | None)."""
    import dbus
    import dbus.service
    from dbus.mainloop.glib import DBusGMainLoop
    DBusGMainLoop(set_as_default=True)
    bus = dbus.SystemBus()
    objects = dbus.Interface(bus.get_object("org.bluez", "/"), "org.freedesktop.DBus.ObjectManager").GetManagedObjects()
    path = next(p for p, ifaces in objects.items() if "org.bluez.Adapter1" in ifaces)
    adapter_obj = bus.get_object("org.bluez", path)
    adapter = dbus.Interface(adapter_obj, "org.bluez.Adapter1")
    manager = dbus.Interface(adapter_obj, "org.bluez.LEAdvertisingManager1")

    def device_props(props):
        data = props.get("ManufacturerData", {}).get(COMPANY)
        if data is not None:
            on_data(bytes(data))
        for u in props.get("UUIDs", []):  # BlueZ keeps old ones too: the inbox drops them as stale
            if u.lower().startswith(f"{MAGIC:02x}"):
                on_data(UUID(str(u)).bytes)

    bus.add_signal_receiver(lambda iface, changed, _gone: iface == "org.bluez.Device1" and device_props(changed),
                            "PropertiesChanged", "org.freedesktop.DBus.Properties", "org.bluez")
    bus.add_signal_receiver(lambda _path, ifaces: device_props(ifaces.get("org.bluez.Device1", {})),
                            "InterfacesAdded", "org.freedesktop.DBus.ObjectManager", "org.bluez")

    def scan():
        # also after bluetoothd restarts; "already in progress" errors are fine
        adapter.SetDiscoveryFilter({"Transport": "le", "DuplicateData": dbus.Boolean(True)},
                                   reply_handler=lambda: None, error_handler=lambda _e: None)
        adapter.StartDiscovery(reply_handler=lambda: None, error_handler=lambda _e: None)
        return True

    class Advertisement(dbus.service.Object):
        payload = b""

        @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="s", out_signature="a{sv}")
        def GetAll(self, _iface):
            return {"Type": "broadcast", "ServiceUUIDs": dbus.Array([str(UUID(bytes=self.payload))], signature="s")}

        @dbus.service.method("org.bluez.LEAdvertisement1")
        def Release(self):
            pass

    adv = Advertisement(bus, "/cz/btautoswitch/advertisement")
    on_air = False

    def failed(e):
        print(f"advertise: failed ({e.get_dbus_name()})", flush=True)

    def advertise(payload):
        nonlocal on_air
        # BlueZ reads the data once at registration: re-register to change it.
        # async, because BlueZ calls GetAll back on us while registering
        if on_air:
            manager.UnregisterAdvertisement(adv, reply_handler=lambda: None, error_handler=lambda _e: None)
        on_air = payload is not None
        if on_air:
            adv.payload = payload
            manager.RegisterAdvertisement(adv, {}, reply_handler=lambda: None, error_handler=failed)

    scan()
    from gi.repository import GLib
    GLib.timeout_add_seconds(60, scan)
    return advertise


def main() -> None:
    base = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    path = base / "bt-autoswitch" / "config.toml"
    if sys.argv[1:] == ["--code"]:
        load_config(path)  # exits with a hint when the file is broken
        print(ensure_code(path))
        return
    cfg = load_config(path)
    print(f"bt-autoswitch: watching {cfg.address}", flush=True)
    # untrusted: every connect the headphones start pops an authorization dialog and audio is refused
    bluetooth("trust", cfg.address)
    me = secrets.randbits(16)
    inbox = Inbox(cfg.key, me) if cfg.key else None
    advertise = None
    if inbox:
        try:
            advertise = start_radio(inbox.add)
            print("bt-autoswitch: BLE handoff on", flush=True)
        except Exception as e:  # no dbus-python or no adapter: work alone, as before
            print(f"bt-autoswitch: BLE handoff off ({e!r})", flush=True)
    state = State()
    last_adv = None
    # With handoff on, the headphones stay blocked here unless this computer wants them.
    # Otherwise BlueZ (ReconnectAttempts) and the headphones keep reconnecting them here,
    # the phone takes them back, and they flap: connected, disconnected, connected...
    holding = advertise is not None

    def tick():
        nonlocal state, last_adv
        sinks, sources = read_streams()
        active = audio_active(sinks, sources)
        connected, blocked = device_state(cfg.address)
        now, wall = time.monotonic(), time.time()
        state, action = step(state, active, connected, now, cfg, wall,
                             inbox.pop() if advertise else None, mic_in_use(sources))
        wanted = wants(state, active, connected, now, cfg)
        commands = hold(action, wanted, connected, blocked) if holding else [action] if action else []
        if advertise:
            # before the action: a connect blocks for seconds, the others should hear us first
            if wanted:
                if last_adv is None or now - last_adv >= ADVERTISE_EVERY:
                    advertise(pack_want(cfg.key, me, wall, state.play_wall))
                    last_adv = now
            elif last_adv is not None:
                advertise(None)
                last_adv = None
        for command in commands:
            bluetooth(command, cfg.address)
        return True

    if advertise:
        from gi.repository import GLib
        loop = GLib.MainLoop()
        try:
            from gi.repository import GLibUnix
            signal_add = GLibUnix.signal_add
        except ImportError:  # PyGObject before 3.52
            signal_add = GLib.unix_signal_add
        for sig in (signal.SIGTERM, signal.SIGINT):
            signal_add(GLib.PRIORITY_HIGH, sig, loop.quit)
        GLib.timeout_add_seconds(1, tick)
        loop.run()
        bluetooth("unblock", cfg.address)  # stopped or uninstalled: leave them usable by hand
        return
    while True:
        tick()
        time.sleep(1)


if __name__ == "__main__":
    main()
