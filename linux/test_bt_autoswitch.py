import unittest

from bt_autoswitch import Config, State, audio_active, step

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

    def test_no_disconnect_while_playing(self):
        self.assertEqual(run([(t, True, True) for t in range(101)]), [])

    def test_failed_connect_backs_off(self):
        self.assertEqual(run([(t, True, False) for t in range(62)]), [(2, "connect"), (32, "connect")])

    def test_no_grab_back_after_takeover(self):
        seq = ([(t, True, True) for t in range(6)]
               + [(t, True, False) for t in range(6, 21)]
               + [(21, False, False)]
               + [(t, True, False) for t in range(22, 26)])
        self.assertEqual(run(seq), [(24, "connect")])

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


if __name__ == "__main__":
    unittest.main()
