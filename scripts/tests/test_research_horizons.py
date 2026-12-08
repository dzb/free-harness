import sys
import unittest
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from factor_ic_study import IndustryBook, forward_exit_index


class ResearchHorizonTest(unittest.TestCase):
    def test_holding_period(self):
        for holding_days in (1, 5, 10, 20):
            with self.subTest(holding_days=holding_days):
                self.assertEqual(10 + holding_days, forward_exit_index(10, holding_days))

    def test_positive_horizon(self):
        for holding_days in (0, -1):
            with self.subTest(holding_days=holding_days):
                with self.assertRaises(ValueError):
                    forward_exit_index(10, holding_days)

    def test_industry_asof(self):
        book = IndustryBook({"000001": "current"},
                            {"000001": [(date(2025, 1, 1), "historical")]})
        self.assertIsNone(book.at("000001", date(2024, 12, 31)))
        self.assertEqual("historical", book.at("000001", date(2025, 1, 1)))
        self.assertEqual("current", book.at("000001", date(2024, 12, 31), allow_current=True))
        self.assertEqual("historical", book.at("000001", date(2025, 1, 2), allow_current=True))

    def test_map_strict_default(self):
        book = IndustryBook({"000001": "current"}, {})
        day = date(2024, 1, 1)
        self.assertEqual({}, book.map_at(day))
        self.assertEqual({"000001": "current"}, book.map_at(day, allow_current=True))


if __name__ == "__main__":
    unittest.main()
