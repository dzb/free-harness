import os
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))

from harness_layout import FACTOR_PANEL_VERSION, factor_panel_dir


class FactorPanelLayoutTest(unittest.TestCase):
    def test_default_requires_current_formula_and_data_revision(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(
            os.environ, {"HARNESS_DATA_DIR_PROP": directory}
        ):
            root = Path(directory)
            base = root / "outputs" / "factor-panel"
            (base / "v7" / "lag90" / "r3").mkdir(parents=True)
            (root / "runtime").mkdir()
            (root / "runtime" / "factor-panel.revision").write_text("r3\n")
            expected = base / FACTOR_PANEL_VERSION / "lag90" / "r3"
            with self.assertRaises(FileNotFoundError) as error:
                factor_panel_dir()
            self.assertIn(str(expected), str(error.exception))
            expected.mkdir(parents=True)
            self.assertEqual(factor_panel_dir(), expected)
            # 更高版本可能来自另一套应用，不能覆盖当前写入端的面板。
            (base / "v10" / "lag90" / "r2").mkdir(parents=True)
            self.assertEqual(factor_panel_dir(), expected)
            (base / "v10" / "lag90" / "r3").mkdir()
            self.assertEqual(factor_panel_dir(), expected)

    def test_default_version_matches_panel_writer(self):
        writer = (SCRIPTS.parent / "free-harness-strategy/src/main/java/com/jujin/harness"
                  / "strategy/FactorPanelStore.java")
        version = re.search(r'\bPANEL_VERSION\s*=\s*"(v\d+)"', writer.read_text())
        self.assertIsNotNone(version)
        self.assertEqual(version.group(1), FACTOR_PANEL_VERSION)


if __name__ == "__main__":
    unittest.main()
