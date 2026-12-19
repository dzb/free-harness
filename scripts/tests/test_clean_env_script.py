import os, subprocess, unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "test-clean-env.sh"

class CleanEnvScriptTest(unittest.TestCase):
    def test_script_is_executable_and_ci_uses_it(self):
        self.assertTrue(os.access(SCRIPT, os.X_OK), "test-clean-env.sh 必须可执行")
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn("./scripts/test-clean-env.sh", ci)

    def test_print_clean_env_strips_injected_vars_and_uses_temp_home(self):
        env = dict(os.environ)
        env.update({
            "HARNESS_DATA_DIR": "/tmp/poison", "HARNESS_APP_DIR": "/tmp/poison",
            "HARNESS_CONFIG_DIR": "/tmp/poison", "FREEWAY_HTTP_PORT": "9999",
            "XDG_CONFIG_HOME": "/tmp/poison", "JENO_HOME": "/tmp/poison",
        })
        r = subprocess.run(["bash", str(SCRIPT), "--print-clean-env"],
                           capture_output=True, text=True, env=env)
        self.assertEqual(r.returncode, 0, r.stderr)
        lines = r.stdout.splitlines()
        self.assertFalse(any(l.startswith(("HARNESS_", "FREEWAY_", "JENO_"))
                             for l in lines), "目标 env 必须被清除")
        self.assertFalse(any(l.startswith("XDG_") and "fh-clean-env" not in l for l in lines),
                         "XDG_* 必须重定向到临时目录")
        home = next(l for l in lines if l.startswith("HOME="))
        self.assertIn("fh-clean-env", home)
        self.assertNotEqual(home, "HOME=" + os.environ.get("HOME", ""))
        self.assertTrue(any(l.startswith("PATH=") for l in lines))

if __name__ == "__main__":
    unittest.main()
