# 更新日志

## v0.2.0 (2026-11-05)

### 破坏性
- **picocli CLI 整体移除**（`fa` 命令不再存在）— Web 是唯一交互面；脚本化场景走 HTTP API
- **自选/持仓落 SQLite** — 旧 `store/watchlist/cn.json` 与 `portfolio.json` 首次启动自动迁移进
  `freeway.db`（default 账户），原文件改名 `*.bak-migrated` 归档；`WatchlistStore` 删除

### 多账户
- 账户 = 自选 + 持仓 + 成交流水的归属单位，绑定 investStyle（诊断风格随账户）
- 新 API：`GET/POST /api/accounts`、`GET/PUT/DELETE /api/accounts/{id}`、
  `GET/POST/DELETE /api/accounts/{id}/watchlist`；旧接口加 `?account=` 参数（缺省 default）
- **universe / account_watchlist 语义拆分**：全市场同步（bootstrap）写入采集域 universe，
  不再污染用户自选页；采集/评分/新鲜度吃 universe，诊断面吃账户自选
- Scheduler `auto_diag` 逐账户 × 各自风格 × 各自自选
- 持仓成交落库原子化（trade+holdings+cash 单事务，SQLite）

### ToolLoopGuard 死循环守卫（借鉴 cindy loop-guard 四层设计）
- 四层判定：连续一字不差(4) → 滑窗指纹 ping-pong(12窗 distinct≤2) → 轮转(16窗 distinct≤4) → 契约错误风暴(同工具同类错误 3 次)
- 节奏排除（结果间隔 ≥30s = 等外部进度，豁免 1-3 层）+ 最终上限（连续 30 次/持续 60 分钟不经复核直接停）
- 纯读侦查白名单（无写入 + 128 次只读 + distinct≤32 + 指纹重复≥4 → 豁免第 2 层）
- 契约错误长度门（>600 字符不参与分类，防"连续编辑含同款错误文案的文件"误判）
- 增量 onResult API（不做 IO、不发复核），供 cortex 循环/诊断管线接入

### Web Search / Fetch（借鉴 Tianshu 链式设计 + DeepSeek API）
- `web_search`：后端链（DeepSeek 官方 search API 首选 → DDG 抓取零配置兜底），凭据缺失/端点不可用静默跳过
- 跑题守卫：HTTP 200 但结果与查询零相关 → 落穿继续走链；全落穿时降级标注返回（低置信兜底）
- `web_fetch`：DeepSeek Fetch 服务端抓取 → 本地直连兜底（SSRF 黑名单含 IPv4 过渡前缀镜像）
- DeepSeek 响应的 rerank_score/authority 直接进结果行（[优质]/[极权威] 标注供 PM 加权）
- 配置：`WEB_TOOLS_ENABLED`（总开关）、`WEB_SEARCH_BACKENDS`、`SEARCH_API_BASE`、`SEARCH_API_KEY`

### 发行与部署（借鉴 soloncode）
- `maven-assembly` 产出 `free-harness-release.tar.gz/zip`：jar + start/stop/systemd + config 样例
- `setup.sh`（`curl | bash`）安装器：java 版本检查、下载解压、配置骨架生成、`--with-systemd` 可选注册
- 数据与程序分离：升级包只覆盖 `bin/`，`~/.free-harness/` 不受影响

### 诊断管线（此前迭代并入本版）
- medium 模式移除（仅 light/full）；辩论轮数 `DIAGNOSIS_DEBATE_ROUNDS` 0-4 可配置（默认 2）
- `PipelineContract` 键契约单一真源；完整性格控按模式+轮数取期望
- PM 决策契约扩展（核心依据/分歧裁决/失效条件/置信锚点）+ 决策-仓位一致性校验
- 7 分析师风格化（StyleDirectives）；Observer 双模式运行；风险辩论一轮一次产出三方
- token 计量（每次诊断输出自身 prompt/completion 成本）
