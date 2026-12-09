import unittest
from intervals import merge_intervals


class HiddenIntervalTests(unittest.TestCase):
    def test_empty(self):
        self.assertEqual(merge_intervals([]), [])

    def test_unsorted_and_touching(self):
        self.assertEqual(
            merge_intervals([(8, 10), (1, 3), (3, 6), (2, 4), (-5, -2)]),
            [(-5, -2), (1, 6), (8, 10)],
        )

    def test_invalid_raises(self):
        with self.assertRaises(ValueError):
            merge_intervals([(1, 4), (7, 5)])


if __name__ == "__main__":
    unittest.main()
