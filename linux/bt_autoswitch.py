#!/usr/bin/env python3
"""bt-autoswitch for Linux: connect the headphones when this computer plays audio,
disconnect them after a stretch of silence so another device can take them."""
import json
import os
import subprocess
import sys
import time
import tomllib
from dataclasses import dataclass, replace
from pathlib import Path

EASYEFFECTS = "com.github.wwmm.easyeffects"


@dataclass
class Config:
    address: str
    idle_seconds: float = 30
    min_play_seconds: float = 2
    retry_seconds: float = 30


@dataclass
class State:
    active_since: float | None = None
    idle_since: float | None = None
    retry_at: float = 0
    suppressed: bool = False  # someone else took the headphones while we played
    was_connected: bool = False
    expect_disconnect: bool = False  # the last disconnect was ours


def _counts(s: dict) -> bool:
    return not s.get("corked") and s.get("properties", {}).get("application.id") != EASYEFFECTS


def audio_active(sink_inputs: list[dict], source_outputs: list[dict]) -> bool:
    """True if an app plays sound, or records a real microphone (a call).
    Uncorked means the app has a running stream, not that it is audible."""
    if any(_counts(s) for s in sink_inputs):
        return True
    # monitor capture (visualizers like cava) is not a call
    return any(_counts(s) and s.get("properties", {}).get("stream.capture.sink") != "true" for s in source_outputs)


def step(state: State, active: bool, connected: bool, now: float, cfg: Config) -> tuple[State, str | None]:
    s = replace(state)
    if active:
        s.idle_since = None
        if s.active_since is None:
            s.active_since = now
    else:
        s.active_since = None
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
    if (active and not connected and not s.suppressed
            and now - s.active_since >= cfg.min_play_seconds and now >= s.retry_at):
        action = "connect"
        s.retry_at = now + cfg.retry_seconds
    elif connected and not active and now - s.idle_since >= cfg.idle_seconds:
        action = "disconnect"
        s.expect_disconnect = True
        s.idle_since = now  # if it fails, retry after another idle period
    return s, action


def load_config(path: Path) -> Config:
    try:
        data = tomllib.loads(path.read_text())
        return Config(address=data["address"],
                      idle_seconds=data.get("idle_seconds", 30),
                      min_play_seconds=data.get("min_play_seconds", 2))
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


def is_connected(address: str) -> bool:
    try:
        return "Connected: yes" in _run("bluetoothctl", "info", address)
    except (OSError, subprocess.SubprocessError):
        return False


def bluetooth(action: str, address: str) -> None:
    try:
        _run("bluetoothctl", action, address, timeout=15)
        print(f"{action} {address}: ok", flush=True)
    except (OSError, subprocess.SubprocessError) as e:
        print(f"{action} {address}: failed ({type(e).__name__})", flush=True)


def main() -> None:
    base = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    cfg = load_config(base / "bt-autoswitch" / "config.toml")
    print(f"bt-autoswitch: watching {cfg.address}", flush=True)
    state = State()
    while True:
        state, action = step(state, audio_active(*read_streams()), is_connected(cfg.address), time.monotonic(), cfg)
        if action:
            bluetooth(action, cfg.address)
        time.sleep(1)


if __name__ == "__main__":
    main()
