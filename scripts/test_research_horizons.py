import unittest
import sys
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from factor_ic_study import IndustryBook, forward_exit_index
class ResearchHorizonTest(unittest.TestCase):
 def test_holding_period(self):
  self.assertEqual(forward_exit_index(10,1),11); self.assertEqual(forward_exit_index(10,5),15)
 def test_positive_horizon(self):
  with self.assertRaises(ValueError): forward_exit_index(10,0)
 def test_industry_asof(self):
  b=IndustryBook({'000001':'current'},{'000001':[(date(2025,1,1),'historical')]})
  self.assertIsNone(b.at('000001',date(2024,12,31))); self.assertEqual(b.at('000001',date(2025,1,2)),'historical')
  self.assertEqual(b.at('000001',date(2024,12,31),allow_current=True),'current')
 def test_map_strict_default(self):
  b=IndustryBook({'000001':'current'},{}); self.assertEqual(b.map_at(date(2024,1,1)),{})
  self.assertEqual(b.map_at(date(2024,1,1),allow_current=True),{'000001':'current'})
if __name__=='__main__': unittest.main()
