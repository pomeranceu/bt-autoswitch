#!/usr/bin/env python3
"""bt-autoswitch for Linux: connect the headphones when this computer plays audio,
disconnect them after a stretch of silence so another device can take them."""
from dataclasses import dataclass, replace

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
        s.suppressed = False
        if s.idle_since is None:
            s.idle_since = now

    if s.was_connected and not connected and active and not s.expect_disconnect:
        s.suppressed = True
    if not connected:
        s.expect_disconnect = False
    s.was_connected = connected

    action = None
    if (active and not connected and not s.suppressed
            and now - s.active_since >= cfg.min_play_seconds and now >= s.retry_at):
        action = "connect"
        s.retry_at = now + cfg.retry_seconds
    elif connected and not active and now - s.idle_since >= cfg.idle_seconds:
        action = "disconnect"
        s.expect_disconnect = True
    return s, action
