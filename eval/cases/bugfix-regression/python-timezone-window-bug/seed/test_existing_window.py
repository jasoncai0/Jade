import unittest
from window_filter import filter_in_window


class ExistingWindowTest(unittest.TestCase):
    def test_same_zone_utc(self):
        events = [
            {"id": "e1", "ts": "2026-11-15T10:00:00Z"},
            {"id": "e2", "ts": "2026-11-15T12:00:00Z"},
        ]
        self.assertEqual(
            filter_in_window(events, "2026-11-15T09:00:00Z", "2026-11-15T11:00:00Z"),
            ["e1"],
        )


if __name__ == "__main__":
    unittest.main()
