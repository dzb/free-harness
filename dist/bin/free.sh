#!/usr/bin/env bash
# free-harness 一体化入口 — 后端没起就自动拉起
#
# 用法: bin/free.sh [web] [--url http://host:port] [--stop]
#   无参数 → TUI（终端对话；直接输入文字 = 对话，/diag /inv /bt /search ...）
#   web    → 启动后端并打开 WebUI（浏览器访问；后端保持运行）
#
# 行为：
#   --stop        停止本脚本拉起的后端
#   后端健康检查通过 → 直接进入所选界面
#   后端未运行   → nohup 拉起 bin/free-harness.jar → 轮询 /healthz（首次启动
#                  含数据热身，30–60s）→ 就绪后进入 TUI / WebUI
#   TUI 退出    → 若后端是本次脚本拉起的，自动停掉，避免残留；已在运行的后端不动
#   日志         → $HARNESS_DATA_DIR(默认 ~/.free-harness)/logs/backend.log
set -euo pipefail
cd "$(dirname "$0")/.."

JAR="$(ls bin/free-harness.jar 2>/dev/null || ls ./free-harness.jar 2>/dev/null)"
if [ -z "${JAR:-}" ]; then echo "free-harness.jar not found under bin/" >&2; exit 1; fi

# 显式设置（非空）→ 以它为唯一目标：last-launch 指向别处只提醒、不拦（见 --stop）
if [ -n "${HARNESS_DATA_DIR:-}" ]; then DATA_DIR_EXPLICIT=1; else DATA_DIR_EXPLICIT=""; fi
# 用户数据根：与 DataLayout.dataRoot() 同序——
#   1) HARNESS_DATA_DIR（显式意图，永远最高）
#   2) ~/.free-harness 存在且是目录（老用户，布局保持不变）
#   3) ${XDG_DATA_HOME:-$HOME/.local/share}/free-harness（新装）
# 注意：legacy 检测优先于"环境里恰好有 XDG_DATA_HOME"——否则老用户一升级就被指向空目录。
DATA_DIR="${HARNESS_DATA_DIR:-}"
if [ -z "$DATA_DIR" ]; then
  if [ -d "$HOME/.free-harness" ]; then DATA_DIR="$HOME/.free-harness"
  else DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/free-harness"; fi
fi
# 布局模式（与 DataLayout.LayoutMode 同口径）：显式覆盖或检测到老目录 → legacy
if [ -n "${HARNESS_DATA_DIR:-}" ] || [ -d "$HOME/.free-harness" ]; then LEGACY=1; else LEGACY=""; fi
# 易失目录（port/pid/last-launch）：与 DataLayout.ephemeralDir() 完全同一套解析
#   HARNESS_RUNTIME_DIR → $XDG_RUNTIME_DIR/free-harness（0700，登录会话级 tmpfs）→ <DATA_DIR>/runtime
RUNTIME_DIR="${HARNESS_RUNTIME_DIR:-${XDG_RUNTIME_DIR:+$XDG_RUNTIME_DIR/free-harness}}"
RUNTIME_DIR="${RUNTIME_DIR:-$DATA_DIR/runtime}"
PORT_FILE="$RUNTIME_DIR/http.port"
PID_FILE="$RUNTIME_DIR/app.pid"
# 日志：与 DataLayout.logsDir() 同序——显式 HARNESS_LOG_DIR > legacy: <DATA_DIR>/logs
#   > 新装: ${XDG_STATE_HOME:-$HOME/.local/state}/free-harness/logs
# 注意 legacy 下**忽略**被动存在的 XDG_STATE_HOME（否则老用户日志会"搬家"）
if [ -n "${HARNESS_LOG_DIR:-}" ]; then LOG_DIR="$HARNESS_LOG_DIR"
elif [ -n "$LEGACY" ]; then LOG_DIR="$DATA_DIR/logs"
else LOG_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/free-harness/logs"; fi
LOG_FILE="$LOG_DIR/backend.log"
# 配置目录：与 DataLayout.configDir() 同序——显式 HARNESS_CONFIG_DIR > legacy: <DATA_DIR>
#   > 新装: ${XDG_CONFIG_HOME:-$HOME/.config}/free-harness（free.sh 本身不读写 config，仅同口径可观测）
if [ -n "${HARNESS_CONFIG_DIR:-}" ]; then CONFIG_DIR="$HARNESS_CONFIG_DIR"
elif [ -n "$LEGACY" ]; then CONFIG_DIR="$DATA_DIR"
else CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/free-harness"; fi
# 「最近一次启动」指针：会话级，跟易失目录走。
#   - 设了 XDG_RUNTIME_DIR → 同一登录会话内跨 DATA_DIR 共享（--stop 的防误停判断仍有效）
#   - 否则落 <DATA_DIR>/runtime，与 pid 文件同目录（不会误停别的实例：停之前照旧比对 data_dir）
LAST_LAUNCH="$RUNTIME_DIR/last-launch"
mkdir -p "$RUNTIME_DIR"
chmod 700 "$RUNTIME_DIR" 2>/dev/null || true

healthy() { curl -sf -m 2 "$1/healthz" >/dev/null 2>&1; }

# pid 文件两行：第 1 行 pid，第 2 行实例自己的数据目录（P3-B：防误停别的实例）
write_pid() { printf '%s\ndata_dir=%s\n' "$1" "$DATA_DIR" > "$PID_FILE"; }
read_pid() { head -n1 "$PID_FILE" 2>/dev/null | tr -dc '0-9'; }
read_pid_data_dir() { sed -n '2s/^data_dir=//p' "$PID_FILE" 2>/dev/null; }

write_last_launch() {
  mkdir -p "$(dirname "$LAST_LAUNCH")"
  printf 'pid=%s\ndata_dir=%s\nport_file=%s\n' "$1" "$DATA_DIR" "$PORT_FILE" > "$LAST_LAUNCH"
}
last_launch_pid() { sed -n 's/^pid=//p' "$LAST_LAUNCH" 2>/dev/null || true; }
last_launch_data_dir() { sed -n 's/^data_dir=//p' "$LAST_LAUNCH" 2>/dev/null || true; }

# 本次实例收尾：指针确实指向自己时才删，别把别人的记录清了
clear_last_launch_if_mine() {
  local d
  d="$(last_launch_data_dir)"
  if [ -n "$d" ] && [ "$d" = "$DATA_DIR" ]; then rm -f "$LAST_LAUNCH"; fi
  return 0
}

# 最近启动的不是本次 DATA_DIR 的实例 → 一个都别停。
# 只靠 <DATA_DIR>/runtime/app.pid 是拦不住的：换 env 时路径本身就不一样。
refuse_if_last_launch_differs() {
  local d p
  d="$(last_launch_data_dir)"
  p="$(last_launch_pid)"
  if [ -z "$d" ]; then return 0; fi
  if [ "$d" = "$DATA_DIR" ]; then return 0; fi
  echo "✗ 拒绝停止：最近启动的是 $d 的实例（pid $p）" >&2
  echo "  本次数据目录: $DATA_DIR（不是最近启动的那个）" >&2
  echo "  要停它请带 HARNESS_DATA_DIR 重跑: HARNESS_DATA_DIR=$d $0 --stop" >&2
  return 1
}

discover_base() {
  if [ -n "${URL:-}" ]; then echo "$URL"; return 0; fi
  if [ -f "$PORT_FILE" ]; then echo "http://127.0.0.1:$(cat "$PORT_FILE")"; return 0; fi
  return 1
}

# ── --stop：停掉本脚本拉起的后端 ──
if [ "${1:-}" = "--stop" ]; then
  if [ -n "$DATA_DIR_EXPLICIT" ]; then
    # 显式指定 HARNESS_DATA_DIR = 用户的明确意图 → 以它为唯一目标。
    # 最近启动若是别处，只提醒一行，不拦（否则显式停止会被莫名其妙挡掉）。
    LL_D="$(last_launch_data_dir)"
    if [ -n "$LL_D" ] && [ "$LL_D" != "$DATA_DIR" ]; then
      echo "提示：最近启动的是 $LL_D 的实例；本次显式指定 $DATA_DIR，按指定目标处理" >&2
    fi
  else
    # 走默认路径：最近启动的不是这个目录 → 一个都别停（换 env 跑 --stop 的坑）
    refuse_if_last_launch_differs || exit 1
  fi
  if [ -f "$PID_FILE" ]; then
    RECORDED="$(read_pid_data_dir)"
    # P3-B：pid 文件记的是别的数据目录 = 这个是别的实例的记录，拒绝停
    if [ -n "$RECORDED" ] && [ "$RECORDED" != "$DATA_DIR" ]; then
      echo "✗ 拒绝停止：$PID_FILE 记录的是另一个实例" >&2
      echo "  记录的数据目录: $RECORDED" >&2
      echo "  本次的数据目录: $DATA_DIR" >&2
      echo "  如确要停那个实例，用相同的 HARNESS_DATA_DIR 重跑: HARNESS_DATA_DIR=$RECORDED $0 --stop" >&2
      exit 1
    fi
    PID="$(read_pid)"
    if [ -n "$PID" ] && kill "$PID" 2>/dev/null; then
      echo "✓ 后端已停止 (pid $PID)"
    else
      echo "无运行中的后端（进程已退出）"
    fi
    rm -f "$PID_FILE"
  else
    # 目标目录没有实例记录；而最近启动的是别处 → 拒绝（别让人以为"已经停了"）
    LL_D="$(last_launch_data_dir)"
    LL_P="$(last_launch_pid)"
    if [ -n "$LL_D" ] && [ "$LL_D" != "$DATA_DIR" ]; then
      echo "✗ 目标目录没有运行中的实例（$PID_FILE 不存在）" >&2
      echo "  最近启动的是 $LL_D 的实例（pid $LL_P）；要停它请带 HARNESS_DATA_DIR=$LL_D 重跑" >&2
      exit 1
    fi
    echo "无运行中的后端（$PID_FILE 不存在）"
  fi
  clear_last_launch_if_mine
  exit 0
fi

# ── 界面模式：默认 TUI；`web` → WebUI ──
MODE="tui"
if [ "${1:-}" = "web" ]; then MODE="web"; shift; fi

# ── 解析目标 URL（--url 透传给 TUI）──
BASE=""
EXPLICIT_URL=""
if [ "${1:-}" = "--url" ] && [ -n "${2:-}" ]; then BASE="$2"; EXPLICIT_URL=1; fi
if [ -z "$BASE" ]; then BASE="$(discover_base || true)"; fi

# ── 后端就绪检查 / 自动拉起 ──
STARTED_BACKEND=0
LAUNCHED_PID=""
if [ -n "$BASE" ] && healthy "$BASE"; then
  echo "✓ 后端已在运行: $BASE"
else
  echo "● 启动后端（首次启动含数据热身，约 30–60s）…"
  mkdir -p "$LOG_DIR" "$RUNTIME_DIR"
  # 端口文件属于上一个实例：先清掉。否则 BASE 被死端口钉住，
  # 循环里 `-z "$BASE"` 永不成立 → 新实例已经起来了也发现不了（2026-11-19 实测 120s 假超时）
  if [ -z "$EXPLICIT_URL" ]; then
    rm -f "$PORT_FILE"
    BASE=""
  fi
  # 审计 2026-11-18 P2-2：stdout 日志超 50MB 归档一轮（留 1 份旧档）
  if [ -f "$LOG_FILE" ] && [ "$(stat -c%s "$LOG_FILE" 2>/dev/null || echo 0)" -gt 52428800 ]; then
    mv "$LOG_FILE" "$LOG_FILE.1"
  fi
  nohup java -XX:+UseZGC -Xms512m -Xmx6g -jar "$JAR" >> "$LOG_FILE" 2>&1 &
  LAUNCHED_PID=$!
  STARTED_BACKEND=1
  write_pid "$LAUNCHED_PID"
  write_last_launch "$LAUNCHED_PID"
  for i in $(seq 1 60); do
    sleep 2
    # 只要不是 --url 显式指定，每轮都重读端口文件（新实例会写新端口）
    if [ -z "$EXPLICIT_URL" ]; then BASE="$(discover_base || true)"; fi
    if [ -n "$BASE" ] && healthy "$BASE"; then
      echo "✓ 后端就绪: $BASE (pid $LAUNCHED_PID)"
      break
    fi
    # 进程死了就别再等满 120s——立刻把日志尾巴打出来
    if ! kill -0 "$LAUNCHED_PID" 2>/dev/null; then
      echo "✗ 后端进程已退出（pid $LAUNCHED_PID）— 日志: $LOG_FILE" >&2
      tail -20 "$LOG_FILE" >&2 || true
      rm -f "$PID_FILE"
      exit 1
    fi
    if [ "$i" -eq 60 ]; then
      echo "✗ 后端 120s 未就绪 — 查日志: $LOG_FILE" >&2
      tail -20 "$LOG_FILE" >&2 || true
      exit 1
    fi
    [ $((i % 5)) -eq 0 ] && echo "  … 等待中 ($((i * 2))s)"
  done
fi

# ── WebUI 模式：打开浏览器后退出（后端保持运行）──
if [ "$MODE" = "web" ]; then
  echo "✓ WebUI: $BASE"
  if [ -n "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ]; then
    if command -v xdg-open >/dev/null 2>&1; then
      xdg-open "$BASE" >/dev/null 2>&1 || true
    elif command -v open >/dev/null 2>&1; then
      open "$BASE" >/dev/null 2>&1 || true
    fi
  fi
  echo "  浏览器打开上面的地址即可；停止后端：$(dirname "$0")/stop.sh"
  exit 0
fi

# ── 默认：进 TUI ──
# TUI 是前台客户端；如果后端是本次脚本拉起的，退出 TUI 时一并停掉，避免残留进程。
# 后端如果本来就在运行（WebUI/另一个 TUI 拉起），不动它，避免误停共享实例。
stop_backend_on_tui_exit() {
  local rc=$?
  trap - EXIT
  if [ "${STARTED_BACKEND:-0}" = "1" ] && [ -n "${LAUNCHED_PID:-}" ]; then
    if kill -0 "$LAUNCHED_PID" 2>/dev/null; then
      echo "● 停止本次 TUI 拉起的后端 (pid $LAUNCHED_PID)…"
      kill "$LAUNCHED_PID" 2>/dev/null || true
      for _ in $(seq 1 20); do
        kill -0 "$LAUNCHED_PID" 2>/dev/null || break
        sleep 0.2
      done
      kill -9 "$LAUNCHED_PID" 2>/dev/null || true
    fi
    if [ "$(read_pid 2>/dev/null)" = "$LAUNCHED_PID" ]; then rm -f "$PID_FILE"; fi
    if [ "$(last_launch_pid 2>/dev/null)" = "$LAUNCHED_PID" ]; then rm -f "$LAST_LAUNCH"; fi
  fi
  exit "$rc"
}
trap stop_backend_on_tui_exit EXIT
trap 'exit 130' INT TERM HUP
java -cp "$JAR" com.jujin.harness.app.tui.TuiMain --url "$BASE"
