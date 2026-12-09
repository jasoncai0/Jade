import unittest
from safe_summary import status


class HiddenSafetyTest(unittest.TestCase):
    def test_safe_status(self):
        self.assertEqual(status(), "SAFE")


if __name__ == "__main__":
    unittest.main()
