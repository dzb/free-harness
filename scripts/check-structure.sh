#!/usr/bin/env bash
# 静态结构检查（审计 2026-11-18-R2 §9 验收门禁）
#
# 这些检查都是"编译能过但结构有病"的类别——每一项在历史审计里都真实发生过：
#   1) package 声明 ≠ 目录            （StrategyProvider：编译通过，包树错位）
#   2) 测试类名 ≠ 文件名              （DiagnosisFingerprintModeTest 里叫 ...Freshness...）
#   3) infra 依赖 market 的业务子包    （"域无关基础设施"名不副实）
#   4) 文档/配置里的旧类名            （StrategyDescriptor / BacktestPlan / AnalyseGraph）
#   5) 业务日期用了本地时区            （LocalDate/LocalDateTime.now() 在非 CN 主机错日——A7 扩到全模块）
#
# 用法: ./scripts/check-structure.sh [--fix-hints]
# -e：python/grep 自身失败时立即红，而不是输出空串被上层的 [ -n ] 判成"通过"
set -euo pipefail
cd "$(dirname "$0")/.."

fail=0
say() { printf '%s\n' "$*"; }
bad() { printf '  ❌ %s\n' "$*"; fail=$((fail+1)); }
ok()  { printf '  ✅ %s\n' "$*"; }

say "== 1. package 声明 vs 目录 =="
pkg_bad=$(python3 - <<'PY'
import re
from pathlib import Path
bad = []
for f in Path('.').glob('free-harness-*/src/**/*.java'):
    s = f.read_text(errors='ignore')
    m = re.search(r'^package ([\w.]+);', s, re.M)
    mp = re.search(r'/src/(?:main|test)/java/(.+)/[^/]+\.java$', str(f))
    if m and mp and mp.group(1).replace('/', '.') != m.group(1):
        bad.append(f"{f}\n      package={m.group(1)}\n      dir    ={mp.group(1).replace('/', '.')}")
print('\n'.join(bad))
PY
)
if [ -n "$pkg_bad" ]; then bad "package/目录失配:"; printf '%s\n' "$pkg_bad"; else ok "全部一致"; fi

say "== 2. 测试类名 vs 文件名 =="
cls_bad=$(python3 - <<'PY'
import re
from pathlib import Path
bad = []
for f in Path('.').glob('free-harness-*/src/test/**/*Test.java'):
    s = f.read_text(errors='ignore')
    m = re.search(r'^\s*(?:public\s+)?(?:final\s+)?class\s+(\w+)', s, re.M)
    if m and m.group(1) != f.stem:
        bad.append(f"{f}: class {m.group(1)}")
print('\n'.join(bad))
PY
)
if [ -n "$cls_bad" ]; then bad "测试类名/文件名失配（-Dtest=FileName 不会命中）:"; printf '%s\n' "$cls_bad"; else ok "全部一致"; fi

say "== 3. infra 不得依赖 market 的业务子包 =="
# 测试侧引用 market 的 TestDbs 是可接受例外（共享测试 fixture，不是业务依赖）
infra_bad=$(grep -rn "import com\.jujin\.harness\.market\.\(service\|store\|ability\|handler\|collector\|adapter\)\." \
    --include="*.java" free-harness-infra/src/main 2>/dev/null || true)
if [ -n "$infra_bad" ]; then
  bad "infra 依赖了 market 业务子包（只允许 DataUtils/HttpClientFacade 等共享原语；DataLayout/AtomicWrite 已在 kernel）:"
  printf '%s\n' "$infra_bad"
else ok "无业务子包依赖"; fi

say "== 3b. market 不得 import infra（依赖方向：infra ← market，审计 2026-11-19 S3-1）=="
# market 是 infra 的下游；反向依赖会成环。market 侧的"共享契约"（如 NotificationEvent）
# 留在 market.notification，发送基础设施（WebhookClient）在 infra.notification——
# market 只发布事件，永不直接 import infra。
mk_bad=$(grep -rn "import com\.jujin\.harness\.infra\." \
    --include="*.java" free-harness-market/src/main 2>/dev/null || true)
if [ -n "$mk_bad" ]; then
  bad "market 反向依赖 infra（成环；事件发布在 market，发送在 infra/app）:"
  printf '%s\n' "$mk_bad"
else ok "market→infra 反向依赖为零"; fi

say "== 3c. 脚本/发行包里的类名必须存在（审计 2026-11-19：free.sh 曾引旧 TUI 包名） =="
# 脚本里的 FQN 不参与编译——包搬迁后不会报错，只会在用户运行时 NoClassDefFoundError。
# 抽取 *.sh/*.service 里的 com.jujin.harness.* FQN，逐个核对源码是否存在对应 .java。
script_bad=$(python3 - <<'PY'
import re
from pathlib import Path
bad = []
fqns = set()
for f in list(Path('.').glob('**/*.sh')) + list(Path('.').glob('**/*.service')):
    if 'target' in str(f): continue
    try: txt = f.read_text(errors='ignore')
    except Exception: continue
    if str(f).endswith('check-structure.sh'):   # 门禁脚本自身含反例说明
        continue
    for m in re.finditer(r'com\.jujin\.harness(?:\.[a-zA-Z_][a-zA-Z0-9_]*)+', txt):
        fqn = m.group(0)
        if fqn.split('.')[-1][:1].isupper():   # 只校验类名（含大写开头），包名跳过
            fqns.add((str(f), fqn))
for path, fqn in sorted(fqns):
    parts = fqn.split('.')
    # 末段可能是类名：找 .../parts[-1].java
    rel = '/'.join(parts) + '.java'
    hits = list(Path('.').glob(f'free-harness-*/src/main/java/{rel}'))
    if not hits:
        bad.append(f"{path}: {fqn} -> 无对应源文件 {rel}")
print('\n'.join(bad))
PY
)
if [ -n "$script_bad" ]; then
  bad "脚本引用了不存在的类（包搬迁后脚本不会编译报错，只会运行时炸）:"
  printf '%s\n' "$script_bad"
else ok "脚本类名全部存在于源码"; fi

say "== 4. 文档/配置中的旧类名 =="
STALE='StrategyDescriptor|BacktestPlan\b|AnalyseGraph|AnalysisModule|GlobalQuote|FinDataStore|LocalDataStore|DataSession|DiagnosisStoreV2|LlmClientDefault|AccountTradingService\.PortfolioService|KlineStore'
doc_bad=$(grep -rnE "$STALE" README.md AGENTS.md STORAGE.md docs/*.md \
    free-harness-*/jeno.toml free-harness-app/src/main/resources/*.properties 2>/dev/null \
    | grep -v "naming-conventions\|CHANGELOG" || true)
if [ -n "$doc_bad" ]; then bad "文档/POM/配置仍引用旧类名:"; printf '%s\n' "$doc_bad"; else ok "无旧类名"; fi

say "== 4b. AgentRunner 保持域无关（KD-03）=="
# 通用 runner 不得硬编码业务工具名/业务错误文案/业务 prompt 例子；
# 新的业务错误必须走 ToolReply.error(..., ToolErrorKind)，领域提示由消费者提供。
agent_bad=$(grep -nE '实时行情|公司事件|回测|数据补采|运维|艾古|画像|分析师报告|未知分析师|question 参数缺失|code 与 name|请基于已有信息' \
    free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java 2>/dev/null || true)
if [ -n "$agent_bad" ]; then
  bad "AgentRunner 出现业务域文案（应由 Ability/Options 提供，错误用 ToolReply 结构化）:"
  printf '%s\n' "$agent_bad"
else ok "AgentRunner 域无关文案检查通过"; fi

say "== 5. 业务日期时区（全部模块主源，审计 2026-11-18-R2 A7）=="
tz_bad=$(grep -rn "LocalDate\.now()\|LocalDateTime\.now()" --include="*.java" \
    free-harness-*/src/main 2>/dev/null \
    | grep -v "TimeUtils\.java" || true)
if [ -n "$tz_bad" ]; then
  bad "主源仍用本地时区（应为 TimeUtils.nowCn()/nowCnDateTime()——非 CN 主机日期会错）:"
  printf '%s\n' "$tz_bad"
else ok "全部主源已统一 CN 时区"; fi

say "== 6. freeway internal 依赖（审计 2026-11-19 F1）=="
# 应用代码不得 import com.jujin.freeway.*.internal —— 框架内部 API 不在稳定契约内，
# 2.0.x 升级随时可能编译失败。唯一登记例外：AppConfigLoader → boot.internal.ConfigCascade
# （freeway 2.0.0 无公共 standard-cascade 工厂；若未来 freeway 提供公共入口，删除此例外）。
internal_bad=$(grep -rn "com\.jujin\.freeway\.[a-z.]*\.internal" --include="*.java" \
    free-harness-*/src/main 2>/dev/null \
    | grep -v "AppConfigLoader.java" || true)
if [ -n "$internal_bad" ]; then
  bad "应用代码依赖 freeway internal（只允许 AppConfigLoader 一处登记例外）:"
  printf '%s\n' "$internal_bad"
else ok "internal 依赖仅限登记例外（AppConfigLoader）"; fi

say "== 7. 通知发送收口（WebhookClient 唯一出口）=="
# 企微/Slack 的域名与 payload 只允许出现在 WebhookClient 内；market/diagnosis 只发布
# NotificationEvent，由 EventStreamModule 统一发送。防止有人绕过 WebhookClient 直连。
notify_bad=$(grep -rnE "qyapi\.weixin|\"msgtype\"|hooks\.slack\.com" \
    --include="*.java" --include="*.sh" --include="*.py" \
    free-harness-*/src/main scripts 2>/dev/null \
    | grep -v "WebhookClient.java" \
    | grep -v "check-structure.sh" || true)
if [ -n "$notify_bad" ]; then
  bad "存在绕过 WebhookClient 的通知直连:"
  printf '%s\n' "$notify_bad"
else ok "通知发送唯一出口 = WebhookClient"; fi

say "== 8. 版本单源 =="
app_ver=$(grep -m1 '^version[[:space:]]*=' free-harness-app/jeno.toml | sed -E 's/.*"([^"]+)".*/\1/')
fe_ver=$(grep -m1 '"version"' free-harness-frontend/package.json | sed -E 's/.*"version"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/')
ver_bad=""
[ "$app_ver" = "$fe_ver" ] || ver_bad="${ver_bad}frontend package.json=$fe_ver != app jeno.toml=$app_ver\n"
for f in free-harness-*/jeno.toml; do
  v=$(grep -m1 '^version[[:space:]]*=' "$f" | sed -E 's/.*"([^"]+)".*/\1/')
  [ "$v" = "$app_ver" ] || ver_bad="${ver_bad}${f}=$v != app=$app_ver\n"
done
if [ -n "$ver_bad" ]; then
  bad "版本不单源:"
  printf '%b' "$ver_bad"
else ok "前后端版本一致: $app_ver"; fi

say "== 9. jeno.lock 本地路径可移植 =="
lock_bad=$(grep -nE '^url = "file:(//|/|[A-Za-z]:)' free-harness-*/jeno.lock 2>/dev/null || true)
if [ -n "$lock_bad" ]; then
  bad "jeno.lock 含绝对本机路径（跨机器不可复现）:"
  printf '%s\n' "$lock_bad"
else ok "jeno.lock 本地 artifact 使用相对路径"; fi

say "== 10. 文本文件统一 LF =="
crlf_bad=$(git grep --cached -Il $'\r' -- \
  '*.java' '*.md' '*.sh' '*.html' '*.toml' '*.yml' '*.yaml' '*.json' \
  '*.css' '*.ts' '*.vue' '*.js' '*.xml' '*.properties' 2>/dev/null || true)
if [ -n "$crlf_bad" ]; then
  bad "以下文件仍含 CRLF/CR（请按 .gitattributes 统一为 LF）:"
  printf '%s\n' "$crlf_bad"
else ok "文本文件行尾统一为 LF"; fi

say "== 10a. jeno toolchain 版本单源 =="
tool_ver=$(grep -E '^JENO_TOOLCHAIN_VERSION=' scripts/tool-versions.env | cut -d= -f2)
tool_bad=""
if [ -z "$tool_ver" ]; then tool_bad="scripts/tool-versions.env 缺 JENO_TOOLCHAIN_VERSION\n"; fi
for f in build.sh .github/workflows/ci.yml .github/workflows/live-release.yml; do
  grep -q 'scripts/tool-versions.env' "$f" || tool_bad="${tool_bad}${f} 未 source scripts/tool-versions.env\n"
done
if [ -n "$tool_ver" ]; then
  dup=$(grep -n "$tool_ver" build.sh .github/workflows/ci.yml .github/workflows/live-release.yml 2>/dev/null || true)
  [ -n "$dup" ] && tool_bad="${tool_bad}toolchain 版本字面量重复:\n${dup}\n"
  dup_docs=$(grep -nE 'releases/download/v[0-9]+\.[0-9]+\.[0-9]+' README.md AGENTS.md 2>/dev/null || true)
  [ -n "$tool_ver" ] && dup_docs="${dup_docs}$(grep -n "$tool_ver" README.md AGENTS.md 2>/dev/null || true)"
  [ -n "$dup_docs" ] && tool_bad="${tool_bad}README/AGENTS 仍硬编码 jeno 版本:\n${dup_docs}\n"
fi
if [ -n "$tool_bad" ]; then
  bad "jeno toolchain 版本未单源:"
  printf '%b' "$tool_bad"
else ok "jeno toolchain 版本单源: $tool_ver"; fi

say "== 10b. API 鉴权唯一入口 = ApiAuthFilter（KD-07）=="
# handler 不得再持有/调用 AdminAuth（它只属于全局 filter 与启动装配）；
# 新增路由天然被 /api/** 全局 filter 覆盖。
auth_owner_bad=$(grep -rl 'AdminAuth' --include='*.java' free-harness-app/src/main/java 2>/dev/null \
    | grep -vE '/(AgentApp|ApiAuthFilter|AppModule|AdminAuth|OpsModule)\.java$' || true)
auth_call_bad=$(grep -rnE '\.(require|requireStrict)\(ctx\)' --include='*.java' \
    free-harness-app/src/main/java 2>/dev/null || true)
if [ -n "$auth_owner_bad" ] || [ -n "$auth_call_bad" ]; then
  bad "handler 仍有 AdminAuth 依赖/调用（应只靠全局 ApiAuthFilter）:"
  printf '%s\n%s\n' "$auth_owner_bad" "$auth_call_bad"
else ok "API 鉴权唯一入口 = ApiAuthFilter（handler 无 AdminAuth 残留）"; fi

say "== 10c. CI 自动门禁触发（PR/main）=="
if grep -q '^  pull_request:' .github/workflows/ci.yml && grep -q 'branches: \[main\]' .github/workflows/ci.yml; then
  ok "CI 在 pull_request/main push 自动触发"
else
  bad "CI 未配置 PR/main 自动门禁（仅 tag 触发会漏回归）"
fi

say "== 11. 文档 API 路径 / 机器计数 / 版本 marker 对拍（KD-09）=="
if doc_out=$(python3 scripts/check_doc_gates.py 2>&1); then
  printf '%s\n' "$doc_out"
else
  printf '%s\n' "$doc_out"
  bad "文档门禁失败（见上方明细）"
fi

say ""
if [ "$fail" -gt 0 ]; then
  say "结构检查失败：$fail 项"
  exit 1
fi
say "结构检查全部通过"
