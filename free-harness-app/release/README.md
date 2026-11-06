# free-harness 发行包

前后端一体的 AI 股票分析平台。`bin/free-harness.jar` 内含 HTTP 后端与 Web 前端，
无需 Node 运行时。数据（SQLite/配置/日志）全部落在 `~/.free-harness/`，升级包只覆盖 jar 与脚本。

## 运行

```bash
bin/start.sh              # 后台启动（端口见 ~/.free-harness/runtime/http.port）
bin/start.sh --foreground # 前台运行
bin/stop.sh status        # 状态
bin/stop.sh               # 停止
```

## 配置

`~/.free-harness/config.json`（首次从 config.example.json 生成）— 至少填 `LLM_API_KEY`。
完整配置项见仓库 docs/configuration.md。

## systemd（可选）

```bash
mkdir -p ~/.config/systemd/user
sed "s/%i$/$(whoami)/" bin/free-harness@.service > ~/.config/systemd/user/free-harness.service
systemctl --user daemon-reload && systemctl --user enable --now free-harness
```

## 数据布局

```
~/.free-harness/
├── config.json          # 配置（升级不覆盖）
├── runtime/http.port    # 端口发现
├── logs/app.log         # 日志
└── store/sqlite/harness.db  # 全部业务数据（K线/财务/账户/自选/持仓/成交/回测历史）
```
