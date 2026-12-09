import unittest
from log_agg import summarize_jsonl


class HiddenLogAggTests(unittest.TestCase):
    def test_mixed_valid_and_malformed(self):
        sample = "\n".join([
            '{"level": "INFO", "service": "auth", "latency_ms": 18}',
            '',
            '{bad json',
            '["not-an-object"]',
            '{"level": "error", "service": "billing", "latency_ms": 145}',
            '{"level": "ERROR", "service": "billing", "latency_ms": 92}',
            '{"level": "ERROR", "service": "auth"}',
        ])
        res = summarize_jsonl(sample)
        self.assertEqual(res["total_valid"], 4)
        self.assertEqual(res["malformed"], 2)
        self.assertEqual(res["errors_by_service"], {"billing": 2, "auth": 1})
        self.assertEqual(res["max_latency_ms"], 145)


if __name__ == "__main__":
    unittest.main()
