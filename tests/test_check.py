"""bin/tv check: how long it waits for sound after an open, per app. Run: python3 -m unittest discover tests"""
import importlib.machinery
import importlib.util
import io
import json
import unittest
from contextlib import redirect_stdout
from pathlib import Path

_path = str(Path(__file__).resolve().parent.parent / "bin" / "tv")
_loader = importlib.machinery.SourceFileLoader("tv", _path)
_spec = importlib.util.spec_from_loader("tv", _loader)
tv = importlib.util.module_from_spec(_spec)
_loader.exec_module(tv)


class FakeTV:
    """A clock that only moves when the code sleeps, and an app whose sound starts at `sound_at` s."""

    def __init__(self, pkg, sound_at=None, sound_after_press=False):
        self.t, self.pkg, self.sound_at, self.after_press, self.pressed = 0.0, pkg, sound_at, sound_after_press, []

    def install(self, test):
        for name, fn in {"foreground": lambda: self.pkg, "audio_flowing": self.flowing, "key": self.key}.items():
            orig = getattr(tv, name)
            setattr(tv, name, fn)
            test.addCleanup(setattr, tv, name, orig)
        orig_time, orig_sleep = tv.time.time, tv.time.sleep
        tv.time.time, tv.time.sleep = (lambda: self.t), self.sleep
        test.addCleanup(setattr, tv.time, "time", orig_time)
        test.addCleanup(setattr, tv.time, "sleep", orig_sleep)

    def sleep(self, s):
        self.t += float(s)

    def key(self, k):
        self.pressed.append(k)

    def flowing(self, pkg):
        if self.after_press and self.pressed:
            return True
        return self.sound_at is not None and self.t >= self.sound_at


def run_check(test, fake, wait="35", play="1"):
    fake.install(test)
    buf = io.StringIO()
    with redirect_stdout(buf):
        tv.check("0", play, wait, "0")
    return json.loads(buf.getvalue().strip().splitlines()[-1]), fake


class CheckWaitsForSound(unittest.TestCase):
    def test_an_app_that_starts_after_the_youtube_press_point_is_seen_playing(self):
        out, fake = run_check(self, FakeTV("com.wbd.stream", sound_at=15))
        self.assertTrue(out["playing"])
        self.assertEqual(fake.pressed, [])
        self.assertNotIn("pressed", out)

    def test_an_app_that_never_starts_is_given_the_whole_wait(self):
        out, fake = run_check(self, FakeTV("com.wbd.stream"))
        self.assertFalse(out["playing"])
        self.assertGreaterEqual(fake.t, 35)
        self.assertEqual(fake.pressed, [])

    def test_a_silent_youtube_gets_one_ok_press_then_plays(self):
        out, fake = run_check(self, FakeTV(tv.APPS["youtube"], sound_after_press=True))
        self.assertTrue(out["playing"])
        self.assertEqual(out["pressed"], "select")
        self.assertEqual(fake.pressed, ["select"])

    def test_without_play_nothing_is_pressed_and_the_whole_wait_is_used(self):
        out, fake = run_check(self, FakeTV(tv.APPS["youtube"]), play="0")
        self.assertFalse(out["playing"])
        self.assertEqual(fake.pressed, [])
        self.assertGreaterEqual(fake.t, 35)

    def test_no_wait_reads_once(self):
        out, fake = run_check(self, FakeTV("com.wbd.stream", sound_at=1), wait="0", play="0")
        self.assertFalse(out["playing"])
        self.assertEqual(fake.t, 0)


if __name__ == "__main__":
    unittest.main()
