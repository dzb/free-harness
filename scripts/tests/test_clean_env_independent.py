import os
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "test-clean-env.sh"
BASH = shutil.which("bash") or "bash"


def parse_env(output):
    result = {}
    for line in output.splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            result[k] = v
    return result


def base_env(tmp_parent, **extra):
    env = dict(os.environ)
    env.update({
        "HARNESS_HOME": "/tmp/poison-data",
        "HARNESS_DATA_DIR": "/tmp/poison-app",
        "HARNESS_CONFIG_DIR": "/tmp/poison-config",
        "HARNESS_ADMIN_TOKEN": "poison-token",
        "FREEWAY_HTTP_PORT": "9999",
        "FREEWAY_DB_URL": "jdbc:sqlite:/tmp/poison.db",
        "XDG_CONFIG_HOME": "/tmp/poison-xdg",
        "JENO_HOME": "/tmp/poison-jeno",
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "JAVA_HOME": "/tmp/fake-jdk",
        "LANG": "C.UTF-8",
        "CI": "true",
        "GITHUB_ACTIONS": "true",
        "GITHUB_WORKSPACE": "/ws/test",
        "TMPDIR": str(tmp_parent),
    })
    env.update(extra)
    return env


class CleanEnvIndependentTest(unittest.TestCase):

    def test_script_is_executable(self):
        self.assertTrue(os.access(SCRIPT, os.X_OK), "test-clean-env.sh 必须可执行")

    def test_print_clean_env_isolates_and_preserves_required_tool_env(self):
        orig_path = os.environ.get("PATH", "/usr/bin:/bin")
        marker = "/tmp/fh-path-marker"
        sep = ";" if os.name == "nt" else ":"
        expected_path = orig_path + sep + marker
        with tempfile.TemporaryDirectory() as tmp_parent:
            r = subprocess.run([BASH, str(SCRIPT), "--print-clean-env"],
                               capture_output=True, text=True,
                               env=base_env(tmp_parent, PATH=expected_path))
            self.assertEqual(0, r.returncode, r.stderr)
            env = parse_env(r.stdout)
            for k in env:
                self.assertFalse(k.startswith(("HARNESS_", "FREEWAY_", "JENO_")),
                                 f"注入变量未清除: {k}")
            self.assertNotIn("poison", r.stdout, "清理后不得残留 poison 值")

            base = Path(env["TMPDIR"]).parent
            self.assertTrue(base.name.startswith("fh-clean-env."),
                            f"HOME/TMPDIR 应在临时隔离目录: {env['TMPDIR']}")
            self.assertEqual(base / "home", Path(env["HOME"]))
            self.assertEqual(base / "tmp", Path(env["TMPDIR"]))
            self.assertEqual(base / "config", Path(env["XDG_CONFIG_HOME"]))
            self.assertEqual(base / "cache", Path(env["XDG_CACHE_HOME"]))
            self.assertEqual(base / "data", Path(env["XDG_DATA_HOME"]))
            self.assertEqual(base / "state", Path(env["XDG_STATE_HOME"]))

            cleaned_path = env.get("PATH")
            self.assertIsNotNone(cleaned_path, "PATH 必须保留")
            self.assertIn(marker, cleaned_path, "PATH 必须保留")
            if os.name != "nt":
                self.assertEqual(expected_path, cleaned_path)
            self.assertEqual("/tmp/fake-jdk", env.get("JAVA_HOME"))
            self.assertEqual("C.UTF-8", env.get("LANG"))
            self.assertEqual("true", env.get("CI"))
            self.assertEqual("true", env.get("GITHUB_ACTIONS"))
            self.assertEqual("/ws/test", env.get("GITHUB_WORKSPACE"))

    def test_print_clean_env_preserves_all_github_prefixed_vars(self):
        with tempfile.TemporaryDirectory() as tmp_parent:
            env_in = base_env(tmp_parent, GITHUB_SHA="abc123",
                              GITHUB_REF="refs/heads/main", GITHUB_RUN_ID="456")
            r = subprocess.run([BASH, str(SCRIPT), "--print-clean-env"],
                               capture_output=True, text=True, env=env_in)
            self.assertEqual(0, r.returncode, r.stderr)
            env = parse_env(r.stdout)
            for k in ("GITHUB_ACTIONS", "GITHUB_WORKSPACE", "GITHUB_SHA",
                      "GITHUB_REF", "GITHUB_RUN_ID"):
                self.assertIn(k, env, f"GITHUB_* 应保留: {k}")
                self.assertEqual(env_in[k], env[k])

    def test_print_clean_env_removes_temp_dir(self):
        with tempfile.TemporaryDirectory() as tmp_parent:
            r = subprocess.run([BASH, str(SCRIPT), "--print-clean-env"],
                               capture_output=True, text=True,
                               env=base_env(tmp_parent))
            self.assertEqual(0, r.returncode, r.stderr)
            leaked = list(Path(tmp_parent).glob("fh-clean-env.*"))
            self.assertEqual([], leaked, f"print 模式退出后临时目录未清理: {leaked}")

    def _run_normal_with_stub(self, tmp_parent):
        fake_bin = Path(tmp_parent) / "fake-bin"
        fake_bin.mkdir()
        marker = Path(tmp_parent) / "stub-jeno-ran"
        jeno = fake_bin / "jeno"
        jeno.write_text(f"#!/bin/sh\necho \"$@\" > '{marker.as_posix()}'\nexit 0\n")
        jeno.chmod(jeno.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
        path = str(fake_bin) + os.pathsep + os.environ.get("PATH", "/usr/bin:/bin")
        # Git Bash 启动时会把 `$HOME/bin` 前置到 PATH（Windows 上即 /c/Users/<u>/bin）：
        # 若真实用户 HOME/bin 里恰好有 jeno shim（如开发机自建的 ~/bin/jeno），它会压过
        # fake-bin 里的 stub → 测试会真的跑起 jeno test。把 HOME 也指到临时目录规避。
        sandbox_home = Path(tmp_parent) / "home"
        sandbox_home.mkdir(exist_ok=True)
        env_in = base_env(tmp_parent, PATH=path, HOME=str(sandbox_home))
        r = subprocess.run([BASH, str(SCRIPT)], capture_output=True, text=True, env=env_in)
        return r, marker

    def test_normal_script_path_exits_zero_with_stub_jeno(self):
        with tempfile.TemporaryDirectory() as tmp_parent:
            r, marker = self._run_normal_with_stub(tmp_parent)
            self.assertEqual(0, r.returncode, r.stdout + r.stderr)
            self.assertTrue(marker.exists(), "正常路径应执行 jeno test（stub 被调用）")
            self.assertIn("[test-clean-env]", r.stdout)

    def test_normal_script_path_removes_temp_dir(self):
        with tempfile.TemporaryDirectory() as tmp_parent:
            r, _ = self._run_normal_with_stub(tmp_parent)
            self.assertEqual(0, r.returncode, r.stdout + r.stderr)
            leaked = list(Path(tmp_parent).glob("fh-clean-env.*"))
            self.assertEqual([], leaked, f"正常执行退出后临时目录未清理: {leaked}")


if __name__ == "__main__":
    unittest.main()
