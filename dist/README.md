# free-harness 发行包

前后端一体的 AI 股票分析平台。`bin/free-harness.jar` 内含 HTTP 后端与 Web 前端，
无需 Node 运行时。升级包只覆盖 jar 与脚本，数据不受影响。

## 运行

```bash
bin/free.sh               # TUI（默认；后端没起会自动拉起）
bin/free.sh web           # WebUI（启动后端并打开浏览器）
bin/start.sh              # 仅后台启动（端口见 $XDG_RUNTIME_DIR/free-harness/http.port 或 legacy ~/.free-harness/runtime/http.port）
bin/start.sh --foreground # 前台运行
bin/stop.sh status        # 状态
bin/stop.sh               # 停止
```

## 配置

老用户 `~/.free-harness/config.toml`（优先）或 `config.json`；新装写 XDG 配置目录（`${XDG_CONFIG_HOME:-~/.config}/free-harness/`）；至少填 `LLM_API_KEY`。
模板：`config.example.toml` / `config.example.json`；两者同时存在时只读 TOML。
可用 `bin/free.sh` 的 `/setup` 向导配置供应商、模型并做真实连通性校验。
完整配置项见仓库 docs/configuration.md。

## systemd（可选）

```bash
mkdir -p ~/.config/systemd/user
sed "s/%i$/$(whoami)/" bin/free-harness@.service > ~/.config/systemd/user/free-harness.service
systemctl --user daemon-reload && systemctl --user enable --now free-harness
```

## 数据布局

两层所有权（细则见仓库 `STORAGE.md`）：

```
<install>/data/                  # app 级（机器共享，~1.9GB 行情库）
├── market.db                    # 行情/因子/财务/事件/universe/覆盖账本
├── experiments.db               # 回测 runs + 验证账本
├── memory/  cache/  backups/

<DATA_ROOT>/                     # 用户级（legacy ~/.free-harness 或 XDG data/free-harness）
├── accounts/{id}.db             # 账户 + 自选/持仓/成交
├── sessions/  diagnosis/  outputs/
# config: legacy <DATA_ROOT>/config.json 或新装 XDG config/free-harness/
# runtime: $XDG_RUNTIME_DIR/free-harness/http.port 或 legacy <DATA_ROOT>/runtime/http.port
# logs: legacy <DATA_ROOT>/logs/app.log 或新装 XDG state/free-harness/logs/app.log
```

启动自检定死 app 级落点（按顺序命中即停）：`HARNESS_APP_DIR` 显式设置 → 用它；
否则部署运行先看安装目录 `data/market.db`（与 `bin/` 同级，自包含），没有就看
`$HARNESS_DATA_DIR/data`（缺省 `~/.free-harness/data`）；两处都没库（首启）→
安装目录 `data/` 可写就落那里，否则落用户池。开发运行恒落用户池。
选中的目录必须可写，不可写直接启动失败并提示 `chown` / `HARNESS_APP_DIR` 两条出路。
启动 banner 会打印实际落点（`data: app=… | user=… | source=…`）。
