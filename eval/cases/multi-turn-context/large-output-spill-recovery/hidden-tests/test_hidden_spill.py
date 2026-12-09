import unittest
import config


class HiddenSpillRecoveryTest(unittest.TestCase):
    def test_extracted_middle_spill_code(self):
        self.assertEqual(config.ERROR_CODE, "E_SPILL_7391")


if __name__ == "__main__":
    unittest.main()
