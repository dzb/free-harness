#!/usr/bin/env bash
# 在干净的临时 HOME / 清空目标环境变量下运行全量 hermetic 测试（D2）。
# 清除 HARNESS_* / FREEWAY_* / XDG_* / JENO_HOME 等可能影响 DataLayout/ConfigCascade 的注入；
# 保留 PATH/JAVA_HOME/LANG/CI 等必要工具环境。仅 print 模式用于脚本自测。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/fh-clean-env.XXXXXX")"
cleanup() { rm -rf "$TMP"; }
trap cleanup EXIT

mkdir -p "$TMP/home" "$TMP/config" "$TMP/cache" "$TMP/data" "$TMP/state" "$TMP/tmp"
# jeno 依赖缓存（freeway/JUnit 等）位于原 HOME/.cache/jeno；保留只读复用，避免干净 HOME 下无法解析依赖。
# DataLayout/ConfigCascade 仍只看临时 HOME 与清空的 HARNESS_*/FREEWAY_*/XDG_*（XDG_CACHE_HOME 仍指向临时目录）。
ORIG_HOME="${HOME:-}"
if [[ -n "$ORIG_HOME" && -d "$ORIG_HOME/.cache/jeno" ]]; then
  ln -s "$ORIG_HOME/.cache/jeno" "$TMP/cache/jeno"
fi

clean_env=(
  "PATH=${PATH:-/usr/local/bin:/usr/bin:/bin}"
  "HOME=$TMP/home"
  "TMPDIR=$TMP/tmp"
  "LANG=${LANG:-en_US.UTF-8}"
  "LC_ALL=${LC_ALL:-}"
  "JAVA_HOME=${JAVA_HOME:-}"
  "CI=${CI:-}"
  "GITHUB_ACTIONS=${GITHUB_ACTIONS:-}"
  "GITHUB_WORKSPACE=${GITHUB_WORKSPACE:-}"
  "XDG_CONFIG_HOME=$TMP/config"
  "XDG_CACHE_HOME=$TMP/cache"
  "XDG_DATA_HOME=$TMP/data"
  "XDG_STATE_HOME=$TMP/state"
)

# 保留全部 GITHUB_*（SHA/REF/RUN_ID 等 CI 元数据），其余 HARNESS_*/FREEWAY_*/JENO_* 等不进入干净环境。
github_env=()
while IFS= read -r line; do
  case "$line" in
    GITHUB_*=*) github_env+=("$line") ;;
  esac
done < <(env)

if [[ "${1:-}" == "--print-clean-env" ]]; then
  # 不用 exec：保持外层 shell 存活，退出时 EXIT trap 清理临时目录
  env -i "${clean_env[@]}" ${github_env[@]+"${github_env[@]}"} /usr/bin/env
  exit $?
fi

cd "$ROOT"
echo "[test-clean-env] HOME=$TMP/home root=$ROOT"
set +e
env -i "${clean_env[@]}" ${github_env[@]+"${github_env[@]}"} bash -c '
  set -euo pipefail
  if [[ ! -f jeno.ws.toml ]]; then
    jeno init --ws
  fi
  jeno test
'
rc=$?
set -e
exit $rc
