import unittest
from formatter import format_record, format_batch


class HiddenFormatterTest(unittest.TestCase):
    def test_turn1_and_turn2_constraints_preserved(self):
        self.assertEqual(format_record(" alice ", 1250), "REC|ALICE|12.50")
        batch = format_batch([("bob", 300), ("refund", -50), ("carol", 450)])
        self.assertEqual(batch, "REC|BOB|3.00\nREC|CAROL|4.50\nTOTAL|2|7.50")


if __name__ == "__main__":
    unittest.main()
