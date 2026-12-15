import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from bt_autoswitch import Config, State, audio_active, is_connected, load_config, read_streams, step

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
