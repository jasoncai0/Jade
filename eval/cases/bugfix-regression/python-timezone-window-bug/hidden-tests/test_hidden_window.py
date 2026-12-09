import unittest
from window_filter import filter_in_window


class HiddenTimezoneWindowTest(unittest.TestCase):
    def test_mixed_timezone_offsets(self):
        # Window: 01:00Z .. 03:00Z
        events = [
            {"id": "shanghai_in", "ts": "2026-11-15T10:00:00+08:00"},  # 02:00Z -> IN
            {"id": "shanghai_out", "ts": "2026-11-15T02:00:00+08:00"}, # prev day 18:00Z -> OUT
            {"id": "ny_boundary", "ts": "2026-11-14T20:00:00-05:00"},  # 01:00Z -> IN
        ]
        self.assertEqual(
            filter_in_window(events, "2026-11-15T01:00:00Z", "2026-11-15T03:00:00Z"),
            ["shanghai_in", "ny_boundary"],
        )


if __name__ == "__main__":
    unittest.main()
