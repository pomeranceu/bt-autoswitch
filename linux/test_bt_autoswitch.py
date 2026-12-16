import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from bt_autoswitch import (Config, Inbox, State, audio_active, ensure_code, hold, is_connected, key_from_code, load_config,
                           pack_want, parse_want, read_streams, step, wants)

CFG = Config(address="2C:BE:EE:A2:62:20")


def run(seq, cfg=CFG):
    """Feed (now, active, connected) tuples through step; return [(now, action)] for actions taken."""
    state, actions = State(), []
    for now, active, connected in seq:
        state, action = step(state, active, connected, now, cfg)
        if action:
            actions.append((now, action))
    return actions


def stream(corked=False, **props):
    return {"corked": corked, "properties": props}


class StepTest(unittest.TestCase):
    def test_connects_after_min_play(self):
        self.assertEqual(run([(t, True, False) for t in range(4)]), [(2, "connect")])

    def test_short_sound_does_not_connect(self):
        seq = [(t / 2, True, False) for t in range(4)] + [(t, False, False) for t in range(2, 6)]
        self.assertEqual(run(seq), [])

    def test_disconnects_after_idle(self):
        self.assertEqual(run([(t, False, True) for t in range(31)]), [(30, "disconnect")])

    def test_failed_disconnect_backs_off(self):
        self.assertEqual(run([(t, False, True) for t in range(62)]), [(30, "disconnect"), (60, "disconnect")])

    def test_no_disconnect_while_playing(self):
        self.assertEqual(run([(t, True, True) for t in range(101)]), [])

    def test_failed_connect_backs_off(self):
        self.assertEqual(run([(t, True, False) for t in range(62)]), [(2, "connect"), (32, "connect")])

    def test_no_grab_back_after_takeover(self):
        seq = ([(t, True, True) for t in range(6)]
               + [(t, True, False) for t in range(6, 21)]
               + [(t, False, False) for t in range(21, 24)]
               + [(t, True, False) for t in range(24, 28)])
        self.assertEqual(run(seq), [(26, "connect")])

    def test_one_silent_tick_keeps_takeover(self):
        seq = ([(t, True, True) for t in range(6)]
               + [(t, True, False) for t in range(6, 10)]
               + [(10, False, False)]
               + [(t, True, False) for t in range(11, 20)])
        self.assertEqual(run(seq), [])

    def test_manual_connect_not_dropped(self):
        seq = [(t, False, False) for t in range(101)] + [(t, False, True) for t in range(101, 106)]
        self.assertEqual(run(seq), [])

    def test_failed_disconnect_then_takeover(self):
        seq = ([(t, False, True) for t in range(31)]
               + [(t, True, True) for t in range(31, 40)]
               + [(t, True, False) for t in range(40, 46)])
        self.assertEqual(run(seq), [(30, "disconnect")])

    def test_own_disconnect_is_not_takeover(self):
        seq = [(t, False, True) for t in range(31)] + [(t, True, False) for t in range(31, 35)]
        self.assertEqual(run(seq), [(30, "disconnect"), (33, "connect")])


KEY = key_from_code("ABCD-EFGH-JKLM-NPQR")
PAIRED = Config(address=CFG.address, key=KEY)
VECTOR = "b201026b49d200000a0409eee0a70186"


class HandoffTest(unittest.TestCase):
    def tick(self, state, active, connected, now, peer_since=None, in_call=False):
        return step(state, active, connected, now, PAIRED, wall=1000 + now, peer_since=peer_since, in_call=in_call)

    def test_idle_holder_releases_at_once(self):
        state, _ = self.tick(State(), False, True, 0)
        state, action = self.tick(state, False, True, 1, peer_since=990)
        self.assertEqual(action, "disconnect")
        _, action = self.tick(state, False, False, 2)
        self.assertIsNone(action)

    def test_newer_player_wins_and_no_grab_back(self):
        state, _ = self.tick(State(), True, True, 0)  # we started playing at wall 1000
        state, action = self.tick(state, True, True, 5, peer_since=1004)
        self.assertEqual(action, "disconnect")
        for t in range(6, 60):
            state, action = self.tick(state, True, False, t)
            self.assertIsNone(action)
            self.assertFalse(wants(state, True, False, t, PAIRED))

    def test_releases_at_most_once_a_minute(self):
        state, actions = State(), []
        for t in range(130):
            # the other device takes them straight back and keeps asking
            state, action = self.tick(state, True, True, t, peer_since=2000 if t % 5 == 0 else None)
            if action:
                actions.append(t)
        self.assertEqual(actions, [0, 60, 120])

    def test_older_player_does_not_win(self):
        state, _ = self.tick(State(), True, True, 0)
        _, action = self.tick(state, True, True, 5, peer_since=999)
        self.assertIsNone(action)

    def test_call_is_never_interrupted(self):
        state, _ = self.tick(State(), True, True, 0)
        _, action = self.tick(state, True, True, 5, peer_since=1004, in_call=True)
        self.assertIsNone(action)

    def test_wants_after_min_play(self):
        state = State()
        for t in range(3):
            state, _ = self.tick(state, True, False, t)
        self.assertTrue(wants(state, True, False, 2, PAIRED))
        self.assertFalse(wants(state, True, True, 2, PAIRED))

    def test_fast_retry_while_peer_lets_go(self):
        state, actions = State(), []
        for t in range(45):
            state, action = self.tick(state, True, False, t)
            if action:
                actions.append(t)
        self.assertEqual(actions, list(range(2, 31, 2)))  # then every 30 s


class ProtocolTest(unittest.TestCase):
    def test_round_trip(self):
        data = pack_want(KEY, 7, 1_800_000_000, 1_799_999_990)
        self.assertEqual(len(data), 16)
        self.assertEqual(parse_want(KEY, data), (7, 1_800_000_000, 1_799_999_990))

    def test_wrong_key_or_tampered_rejected(self):
        data = pack_want(KEY, 7, 1_800_000_000, 1_799_999_990)
        self.assertIsNone(parse_want(key_from_code("ZZZZ-ZZZZ-ZZZZ-ZZZZ"), data))
        self.assertIsNone(parse_want(KEY, data[:10] + b"\x00" + data[11:]))

    def test_code_ignores_case_and_dashes(self):
        self.assertEqual(key_from_code("abcd efgh-jklm npqr"), KEY)

    def test_vector_shared_with_android(self):
        # same bytes in android/src/test/java/cz/btautoswitch/ProtocolTest.java
        self.assertEqual(pack_want(KEY, 0x0102, 1_800_000_000, 1_799_999_990).hex(),
                         VECTOR)

    def test_age_is_capped_and_survives_uuid(self):
        from uuid import UUID
        data = pack_want(KEY, 7, 1_800_000_000, 0)
        self.assertEqual(parse_want(KEY, UUID(str(UUID(bytes=data))).bytes), (7, 1_800_000_000, 1_800_000_000 - 0xFFFF))

    def test_inbox(self):
        box = Inbox(KEY, me=1)
        box.add(pack_want(KEY, 1, 1000, 990), wall=1000)  # our own
        box.add(pack_want(KEY, 2, 900, 890), wall=1000)  # stale
        self.assertIsNone(box.pop())
        msg = pack_want(KEY, 2, 1000, 995)
        box.add(msg, wall=1001)
        box.add(msg, wall=1002)  # repeated advertisement
        self.assertEqual(box.pop(), 995)
        box.add(msg, wall=1003)
        self.assertIsNone(box.pop())


class HoldTest(unittest.TestCase):
    def test_release_blocks(self):
        self.assertEqual(hold("disconnect", False, True, False), ["block"])

    def test_connect_unblocks_first(self):
        self.assertEqual(hold("connect", True, False, True), ["unblock", "connect"])
        self.assertEqual(hold("connect", True, False, False), ["connect"])

    def test_wanting_between_attempts_stays_unblocked(self):
        self.assertEqual(hold(None, True, False, True), ["unblock"])
        self.assertEqual(hold(None, True, False, False), [])

    def test_idle_and_free_gets_blocked(self):
        self.assertEqual(hold(None, False, False, False), ["block"])
        self.assertEqual(hold(None, False, False, True), [])

    def test_connected_by_hand_is_left_alone(self):
        self.assertEqual(hold(None, False, True, False), [])


class AudioActiveTest(unittest.TestCase):
    def test_playing_stream_is_activity(self):
        self.assertTrue(audio_active([stream(**{"application.name": "Riff"})], []))

    def test_corked_stream_is_not_activity(self):
        self.assertFalse(audio_active([stream(corked=True)], []))

    def test_mic_capture_is_activity(self):
        self.assertTrue(audio_active([], [stream(**{"application.name": "Discord"})]))

    def test_monitor_capture_is_not_activity(self):
        self.assertFalse(audio_active([], [stream(**{"application.name": "cava", "stream.capture.sink": "true"})]))

    def test_easyeffects_is_not_activity(self):
        ee = stream(**{"application.id": "com.github.wwmm.easyeffects"})
        self.assertFalse(audio_active([ee], [ee]))


class IoTest(unittest.TestCase):
    def test_load_config(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d, "config.toml")
            p.write_text('address = "2C:BE:EE:A2:62:20"\n')
            self.assertEqual(load_config(p), Config(address="2C:BE:EE:A2:62:20"))

    def test_load_config_missing_address_exits(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d, "config.toml")
            p.write_text("idle_seconds = 10\n")
            with self.assertRaises(SystemExit):
                load_config(p)

    def test_ensure_code_creates_once(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d, "config.toml")
            p.write_text('address = "2C:BE:EE:A2:62:20"')
            code = ensure_code(p)
            self.assertRegex(code, r"^[A-Z2-9]{4}(-[A-Z2-9]{4}){3}$")
            self.assertEqual(ensure_code(p), code)
            self.assertEqual(load_config(p).key, key_from_code(code))

    def test_read_streams_survives_failure(self):
        with mock.patch("subprocess.run", side_effect=FileNotFoundError):
            self.assertEqual(read_streams(), ([], []))

    def test_is_connected_parses_output(self):
        for out, want in (("\tConnected: yes\n", True), ("\tConnected: no\n", False)):
            done = subprocess.CompletedProcess([], 0, stdout=out)
            with mock.patch("subprocess.run", return_value=done):
                self.assertEqual(is_connected(CFG.address), want)


if __name__ == "__main__":
    unittest.main()
