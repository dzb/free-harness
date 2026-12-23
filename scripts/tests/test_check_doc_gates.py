import importlib.util
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("check_doc_gates", ROOT / "scripts/check_doc_gates.py")
gates = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gates)


class CheckDocGatesTest(unittest.TestCase):
    def test_braces_and_route_match(self):
        rs = {"/api/a/{id}", "/api/a/{id}/x", "/api/b"}
        self.assertEqual(
            set(gates.expand_braces("/api/{a,b}")), {"/api/a", "/api/b"})
        self.assertTrue(gates.route_matches("/api/a/{id}/x", rs))
        self.assertTrue(gates.route_matches("/api/a/123", rs))
        self.assertFalse(gates.route_matches("/api/missing", rs))

    def test_repository_gate_passes_and_known_allowlist_is_explicit(self):
        self.assertEqual(gates.main(), 0)
        for path in ("/api/qt/stock/kline/get", "/api/diagnosis/{code}"):
            self.assertIn(path, gates.ALLOW)


if __name__ == "__main__":
    unittest.main()
