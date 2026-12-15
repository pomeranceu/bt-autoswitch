# Linux background program Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A background program for Linux that connects the headphones when this computer starts playing audio and disconnects them after 30 s of silence.

**Architecture:** One stdlib-only Python file polls once a second: it reads audio streams from `pactl -f json` and the headphone state from `bluetoothctl info`, then a pure decision function `step()` returns connect, disconnect or nothing. A systemd user service starts it at login. `install.sh` installs it from a clone or straight from GitHub.

**Tech Stack:** Python 3.11+ stdlib (`tomllib`, `subprocess`, `unittest`), `pactl` (PipeWire's pulse layer), `bluetoothctl` (BlueZ), systemd user units, bash.

**Spec:** `docs/superpowers/specs/2026-12-15-bt-autoswitch-design.md`

## Global Constraints

- Invisible: no window, no tray icon, no notifications. Starts by itself at login.
- Disconnect after 30 s of silence (`idle_seconds = 30`, default).
- Must not fight the user or another device; must not spam errors when the headphones are out of range.
- No dependencies beyond Python stdlib, `pactl`, `bluetoothctl`, systemd.
- Download and run: one install command.

## Review Focus

1. Another device (phone, PC) takes the headphones while this computer plays: no grabbing back until this computer's audio stops and starts again. Test: `test_no_grab_back_after_takeover` (Task 1).
2. Headphones out of range or busy in a call elsewhere (connect fails): retry at most every 30 s. Test: `test_failed_connect_backs_off` (Task 1).
3. A short notification sound (under 2 s): no connect. Test: `test_short_sound_does_not_connect` (Task 1).
4. Visualizers (`cava`) recording a monitor, and EasyEffects' own streams, count as silence. Tests: `test_monitor_capture_is_not_activity`, `test_easyeffects_is_not_activity` (Task 1).
5. `pactl` or `bluetoothctl` fails (PipeWire restarting, Bluetooth off): the loop keeps running and treats audio as silent. Test: `test_read_streams_survives_failure` (Task 2).

---

### Task 1: Decision logic

**Files:**
- Create: `linux/bt_autoswitch.py`
- Test: `linux/test_bt_autoswitch.py`

**Interfaces:**
- Produces:
  - `@dataclass Config: address: str; idle_seconds: float = 30; min_play_seconds: float = 2; retry_seconds: float = 30`
  - `@dataclass State: active_since: float | None = None; idle_since: float | None = None; retry_at: float = 0; suppressed: bool = False; was_connected: bool = False; expect_disconnect: bool = False`
  - `audio_active(sink_inputs: list[dict], source_outputs: list[dict]) -> bool`
  - `step(state: State, active: bool, connected: bool, now: float, cfg: Config) -> tuple[State, str | None]` — action is `"connect"`, `"disconnect"` or `None`

Rules for `audio_active`: a sink input counts if `corked` is false and `properties["application.id"]` is not `com.github.wwmm.easyeffects`. A source output (a call's microphone) counts by the same rules, except one whose `properties["stream.capture.sink"] == "true"` (monitor capture) never counts.

Rules for `step` (in this order):
- Track `active_since` (set when `active` turns true, cleared when false) and `idle_since` (likewise for silence).
- `was_connected and not connected and active and not expect_disconnect` means someone else took the headphones: set `suppressed = True`. `suppressed` clears when `active` is false.
- Connect when `active`, not `connected`, not `suppressed`, `now - active_since >= min_play_seconds` and `now >= retry_at`; set `retry_at = now + retry_seconds`.
- Disconnect when `connected` and not `active` and `now - idle_since >= idle_seconds`; set `expect_disconnect = True`. It clears on the next step where `connected` is false.
- Always store `was_connected = connected`.

- [ ] **Step 1: Write the failing tests** (`unittest`, a helper `run(states)` feeding `(active, connected, now)` tuples through `step` and collecting actions)
  - `test_connects_after_min_play`: active from t=0, disconnected → no action at t=1, `"connect"` at t=2.
  - `test_short_sound_does_not_connect`: active t=0..1.5, then silent → no action at any step.
  - `test_disconnects_after_idle`: connected, silent from t=0 → `None` at t=29, `"disconnect"` at t=30.
  - `test_no_disconnect_while_playing`: connected and active for t=0..100 → no action.
  - `test_failed_connect_backs_off`: active, never connected, t=0..61 step 1 s → within t=0..61 the only actions are `"connect"` at t=2 and t=32.
  - `test_no_grab_back_after_takeover`: active + connected t=0..5, active + disconnected t=6..20 → no action; then silent at t=21, active from t=22 → `"connect"` at t=24.
  - `test_own_disconnect_is_not_takeover`: after our `"disconnect"`, audio starts 1 s later → `"connect"` 2 s after that.
  - `test_playing_stream_is_activity`, `test_corked_stream_is_not_activity`, `test_mic_capture_is_activity`, `test_monitor_capture_is_not_activity`, `test_easyeffects_is_not_activity` for `audio_active`, with dicts shaped like `pactl -f json` output (`{"corked": false, "properties": {...}}`).

- [ ] **Step 2: Run tests, expect FAIL** — `python3 -m unittest -v linux/test_bt_autoswitch.py` → ImportError / AttributeError.

- [ ] **Step 3: Implement `Config`, `State`, `audio_active`, `step`** in `linux/bt_autoswitch.py` per the rules above. `step` returns a new `State` via `dataclasses.replace`.

- [ ] **Step 4: Run tests, expect PASS** — same command, all OK.

- [ ] **Step 5: Commit** — `git add linux/ && git commit -m "Linux: decision logic"`

### Task 2: System I/O and main loop

**Files:**
- Modify: `linux/bt_autoswitch.py`
- Test: `linux/test_bt_autoswitch.py`

**Interfaces:**
- Consumes: `Config`, `State`, `audio_active`, `step` (Task 1)
- Produces:
  - `load_config(path: Path) -> Config` — TOML with keys `address` (required), `idle_seconds`, `min_play_seconds`; missing file or `address` exits with a one-line message naming the path.
  - `read_streams() -> tuple[list[dict], list[dict]]` — `pactl -f json list sink-inputs` and `... source-outputs`; any failure returns `([], [])`.
  - `is_connected(address: str) -> bool` — `"Connected: yes"` in `bluetoothctl info <address>`; failure returns `False`.
  - `bluetooth(action: str, address: str) -> None` — `bluetoothctl <action> <address>` with a 15 s timeout; logs one line on failure, never raises.
  - `main() -> None` — config at `$XDG_CONFIG_HOME/bt-autoswitch/config.toml` (default `~/.config/...`); loop: read, `step`, act, `time.sleep(1)`, using `time.monotonic()`.

- [ ] **Step 1: Write failing tests**
  - `test_load_config`: temp file `address = "2C:BE:EE:A2:62:20"` → `Config(address="2C:BE:EE:A2:62:20", idle_seconds=30, ...)`.
  - `test_load_config_missing_address_exits`: `assertRaises(SystemExit)`.
  - `test_read_streams_survives_failure`: patch `subprocess.run` to raise `FileNotFoundError` → `([], [])`.
  - `test_is_connected_parses_output`: patch `subprocess.run` stdout `"\tConnected: yes\n"` → `True`; `"\tConnected: no\n"` → `False`.

- [ ] **Step 2: Run tests, expect FAIL.**
- [ ] **Step 3: Implement** the functions above plus `if __name__ == "__main__": main()`. Log with `print(..., flush=True)` (journald collects it); log only actions and failures, not each poll.
- [ ] **Step 4: Run tests, expect PASS.**
- [ ] **Step 5: Manual check on this machine** — write `~/.config/bt-autoswitch/config.toml` with the headphone address, run `python3 linux/bt_autoswitch.py`; pause all audio → disconnect after ~30 s; start music → connect within ~3 s.
- [ ] **Step 6: Commit** — `git commit -am "Linux: I/O and main loop"`

### Task 3: Service, installer, README

**Files:**
- Create: `linux/bt-autoswitch.service`, `linux/install.sh`
- Modify: `README.md`

**Interfaces:**
- Consumes: `linux/bt_autoswitch.py` with `main()`.
- Produces: the install command `curl -fsSL https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/linux/install.sh | bash`

Service: `[Service] ExecStart=%h/.local/bin/bt-autoswitch`, `Restart=on-failure`, `RestartSec=5`; `[Install] WantedBy=default.target`.

`install.sh` (`set -euo pipefail`):
- Copies `bt_autoswitch.py` to `~/.local/bin/bt-autoswitch` (mode 755) and the unit to `~/.config/systemd/user/`: from the script's own directory when run from a clone, else downloaded from `https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/linux/`.
- If `~/.config/bt-autoswitch/config.toml` is missing: takes the address from `$1`, else lists `bluetoothctl devices Paired` with numbers and asks which (reading from `/dev/tty`, so it works under `curl | bash`); never overwrites an existing config.
- `systemctl --user daemon-reload && systemctl --user enable --now bt-autoswitch`.
- `--uninstall`: disable and stop the service, remove the two files, keep the config.
- Checks `python3`, `pactl`, `bluetoothctl` exist first and names any missing one.

- [ ] **Step 1: Write the files.**
- [ ] **Step 2: `bash -n linux/install.sh`** → no output.
- [ ] **Step 3: Run `linux/install.sh 2C:BE:EE:A2:62:20` here** → `systemctl --user is-active bt-autoswitch` prints `active`; `journalctl --user -u bt-autoswitch` shows the start line.
- [ ] **Step 4: Repeat the manual check from Task 2 Step 5 with the service.**
- [ ] **Step 5: README** — Linux install command, uninstall command, config keys, how to read the log, and the one-time Linux/macOS key sync steps (pair in macOS, read the link key, write it into `/var/lib/bluetooth/<adapter>/<device>/info` under `[LinkKey]`, restart `bluetooth`).
- [ ] **Step 6: Commit and push** — `git add -A && git commit -m "Linux: service, installer, README" && git push`
