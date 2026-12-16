#!/bin/bash
#
# free-harness installer
# Usage: curl -fsSL <release-url>/setup.sh | bash
#
set -e

VERSION="__VERSION__"
PACKAGE_URL="https://github.com/dzb/free-harness/releases/download/${VERSION}/free-harness-release.tar.gz"
INSTALL_DIR="${HARNESS_INSTALL_DIR:-$HOME/free-harness}"
TEMP_DIR="$(mktemp -d)"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[0;33m'; NC='\033[0m'
info()  { echo -e "${GREEN}[INFO]${NC} $1"; }
warn()  { echo -e "${YELLOW}[WARN]${NC} $1"; }
error() { echo -e "${RED}[ERROR]${NC} $1"; }
trap 'rm -rf "$TEMP_DIR"' EXIT

command -v java >/dev/null 2>&1 || { error "java not found — free-harness requires JDK 25+ (https://jdk.java.net)"; exit 1; }
JAVA_VER=$(java -version 2>&1 | head -1 | grep -oE '[0-9]+' | head -1)
if [ "$JAVA_VER" -lt 25 ]; then
  warn "java version $JAVA_VER detected — 25+ recommended"
fi

info "Downloading free-harness ${VERSION} ..."
if command -v curl >/dev/null 2>&1; then
  curl -fSL --progress-bar -o "$TEMP_DIR/release.tar.gz" "$PACKAGE_URL"
else
  wget -q --show-progress -O "$TEMP_DIR/release.tar.gz" "$PACKAGE_URL"
fi

info "Installing to $INSTALL_DIR ..."
mkdir -p "$INSTALL_DIR"
tar -xzf "$TEMP_DIR/release.tar.gz" -C "$TEMP_DIR"
# 覆盖 jar 与脚本，保留用户已有的 ~/.free-harness（配置/数据库/日志均在 HOME 下，不受影响）
rm -rf "$INSTALL_DIR/bin"
cp -r "$TEMP_DIR/free-harness/bin" "$INSTALL_DIR/bin"
cp "$TEMP_DIR/free-harness/config.example.json" "$INSTALL_DIR/config.example.json" 2>/dev/null || true
chmod +x "$INSTALL_DIR/bin/"*.sh

# 首次安装：生成配置骨架（配置目录与 DataLayout.configDir() 同口径，避免新装误触 legacy）
if [ -n "${HARNESS_CONFIG_DIR:-}" ]; then CONFIG_DIR="$HARNESS_CONFIG_DIR"
elif [ -n "${HARNESS_DATA_DIR:-}" ] || [ -d "$HOME/.free-harness" ]; then CONFIG_DIR="${HARNESS_DATA_DIR:-$HOME/.free-harness}"
else CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/free-harness"; fi
CONFIG="$CONFIG_DIR/config.json"
if [ ! -f "$CONFIG" ]; then
  mkdir -p "$CONFIG_DIR"
  cp "$INSTALL_DIR/config.example.json" "$CONFIG"
  info "Config skeleton written to $CONFIG — 填入 LLM_API_KEY 后重启"
fi

# systemd（可选）
if command -v systemctl >/dev/null 2>&1 && [ "${1:-}" = "--with-systemd" ]; then
  mkdir -p "$HOME/.config/systemd/user"
  sed "s/%i$/$(whoami)/" "$INSTALL_DIR/bin/free-harness@.service" \
    > "$HOME/.config/systemd/user/free-harness.service"
  systemctl --user daemon-reload
  info "systemd user unit installed: systemctl --user enable --now free-harness"
fi

info "Installed ${VERSION} at $INSTALL_DIR"
echo ""
echo "  启动:   $INSTALL_DIR/bin/start.sh"
echo "  状态:   $INSTALL_DIR/bin/stop.sh status"
echo "  停止:   $INSTALL_DIR/bin/stop.sh"
echo "  TUI:    $INSTALL_DIR/bin/free.sh"
echo "  前端:   启动后访问 http://localhost:<port>（端口见运行日志/ runtime/http.port 或 XDG_RUNTIME_DIR/free-harness/http.port）"
