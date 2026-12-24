# 因子 DSL v1 设计

> 状态：**v1 已落地（E1–E7，2026-12-16）**：`factor_create`/`factor_validate`/`factor_get`/`factor_list`、`factor_run`/状态/取消、`screen_factor`、自定义评分与全市场 PIT 面板、自定义画像回测（单策略/多策略）均已接入；生命周期/GC 见 `docs/dsl-lifecycle.md`，策略规格见 `docs/strategy-spec.md`。
> 范围：Agent 在对话中设计、校验、保存**因子表达式**；不包含任意 Python/JS 脚本执行，
> 也不包含自定义策略的完整执行规则。
> 目标：把“用户描述 → Agent 写 DSL → 静态校验 → 样本数据校验 → 保存 draft”做成
> 可审批、可复现、无任意代码执行的闭环。
> 生命周期、版本引用、废弃与清理见 [dsl-lifecycle.md](dsl-lifecycle.md)。

## 一、定位

因子 DSL 是**声明式、纯函数、按日截面求值**的表达式语言。它只回答：

> 对某只股票、某个 `asOf` 交易日，用截至该日的数据算出一个因子值。

它不负责：

- 任意文件/网络/子进程访问
- 用户自定义函数、循环、递归、导入模块
- 策略的调仓、止损、仓位管理
- 直接把源码当 Python/JS 执行

策略侧后续用独立的 `StrategySpec`（声明式 JSON）引用因子；策略执行逻辑仍由
`BacktestAssembly`/`TradingStrategy` 解释，不进入 DSL。

## 二、示例

```text
# 低波动 + 盈利质量
factor low_vol_quality {
    description: "低波动盈利质量组合"
    params: {
        window: int = 60 [20, 250];
    }
    value:
        0.6 * (-ts_std(return_1d, $window))
      + 0.4 * roe;
    normalize: rank;
    min_history: 120;
    tags: ["lowvol", "quality"];
}
```

求值语义：

1. 对每个 `(date, code)`，所有字段取 **date 收盘后可见** 的值。
2. 时间序列函数只使用 `[date - n + 1, date]` 窗口，绝不看未来。
3. `$window` 取参数值；参数范围在保存/校验时检查。
4. 表达式得到原始值；`normalize: rank` 在当日截面内转成 0–100。
5. 最终因子以 `custom:<id>@<version>` 标识，可被后续评分/策略引用。

## 三、词法与语法

### 3.1 词法

- 标识符：`[A-Za-z_][A-Za-z0-9_]*`
- 参数引用：`$` + 标识符，如 `$window`
- 数字：十进制整数/浮点；不支持 `NaN`/`Infinity`
- 字符串：双引号，支持 `\"`、`\\`、`\n`、`\t`
- 注释：`#` 到行尾；`//` 到行尾
- 关键字：`factor`、`description`、`params`、`value`、`normalize`、`min_history`、
  `tags`、`int`、`float`、`bool`、`true`、`false`、`and`、`or`、`not`
- 大小写敏感；空白与换行不参与语义，声明以 `;` 结束

### 3.2 EBNF

```ebnf
document      := "factor" IDENT "{" meta+ "}" ;
meta          := description | params | value | normalize | min_history | tags ;
description   := "description" ":" STRING ";" ;
params        := "params" ":" "{" paramDecl* "}" ;
paramDecl     := IDENT ":" type ("=" literal)? ("[" number "," number "]")? ";" ;
value         := "value" ":" expr ";" ;
normalize     := "normalize" ":" ("rank" | "zscore") ";" ;
min_history   := "min_history" ":" INT ";" ;
tags          := "tags" ":" "[" STRING ("," STRING)* "]" ";" ;

type          := "int" | "float" | "bool" ;
literal       := ["-"] (INT | FLOAT) | "true" | "false" ;

expr          := orExpr ;
orExpr        := andExpr ("or" andExpr)* ;
andExpr       := notExpr ("and" notExpr)* ;
notExpr       := "not" notExpr | equality ;
equality      := comparison (("==" | "!=") comparison)? ;
comparison    := additive (("<" | "<=" | ">" | ">=") additive)? ;
additive      := multiplicative (("+" | "-") multiplicative)* ;
multiplicative:= unary (("*" | "/" | "%") unary)* ;
unary         := "-" unary | primary ;
primary       := number
               | "true" | "false"
               | field
               | paramsRef
               | funcCall
               | "(" expr ")" ;

field         := IDENT ;
paramsRef     := "$" IDENT ;
funcCall      := IDENT "(" [expr ("," expr)*] ")" ;
number        := INT | FLOAT ;
```

词法补充：

```text
INT    := [0-9]+
FLOAT  := [0-9]+ "\." [0-9]+ ([eE] [+-]? [0-9]+)?
```

不支持 `null` 字面量；缺失值只能由字段/函数产生。参数默认值与范围必须类型兼容；
`int` 参数的范围必须是整数。

约束：

- `value` 恰好一次；`description`、`normalize`、`min_history`、`tags` 至多一次。
- `factor` 后的 IDENT 必须等于 `factor_create` 的 `id`（保存时校验）。
- 参数最多 16 个；参数名不得与字段名冲突；`int` 参数的范围必须是整数，
  范围端点与参数类型兼容（`float` 可用小数）。
- 表达式最大 256 个 AST 节点、深度 32；源码最大 64 KiB。
- `value` 缺少、重复或空表达式 → `PARSE_ERROR`/`TYPE_ERROR`。
- 比较运算不支持链式（`a < b < c` 必须写成 `a < b and b < c`）。

## 四、类型与求值

### 4.1 类型

只有四种：

| 类型 | 用途 |
|---|---|
| `number` | 因子原始值，允许浮点 |
| `bool` | 条件（`if` 第一参数、`and/or/not`） |
| `category` | 行业/板块等分组字段，仅用于 `group_*` |
| `null` | 缺失值 |

`bool` 不能参与算术；`category` 不能参与算术或时间序列函数；`if` 第一参数
和 `and/or/not` 的操作数必须是 `bool`。参数只允许 `int`/`float`/`bool`，
不允许字符串或分组字段。

### 4.2 缺失值与三值逻辑

- 算术/比较/时间序列函数对 `null` **严格传播**：任一必需输入为 null，结果 null。
  `fill_null`、`is_null`、`if` 是显式例外。
- `min/max` 任一参数 null → null（不做“忽略 null”的隐式聚合）。
- 三值逻辑（Kleene）：
  - `and`：任一 false → false；两个 true → true；其余 → null
  - `or`：任一 true → true；两个 false → false；其余 → null
  - `not`：null → null
  - 比较：任一操作数 null → null
- 除法分母为 0、log 非正数、窗口不足 → `null`，并累计到 `summary.nulls`。
- 截面函数跳过 `null`；当日有效样本少于 `MIN_CROSS_SECTION`（默认 20）时返回 `null`。
  `group_*` 的组内有效样本少于 5 时返回 `null`。
- 最终 `null` 不写入因子面板；覆盖率进入校验报告，不静默填 50。

### 4.3 时间序列函数

窗口 `n` 必须是整数字面量或 `int` 参数，取值 `1..250`；`n` 为 `$param` 时使用其
**默认值**做静态上限检查，运行时再检查实际范围。

| 函数 | 语义 |
|---|---|
| `lag(x, n)` | `x[t-n]` |
| `delta(x, n)` | `x[t] - x[t-n]` |
| `pct_change(x, n)` | `x[t]/x[t-n] - 1` |
| `ts_mean(x, n)` | 窗口均值 |
| `ts_std(x, n)` | 窗口样本标准差；`n<2` 返回 `null` |
| `ts_min(x, n)` / `ts_max(x, n)` | 窗口最小/最大 |
| `ts_sum(x, n)` | 窗口求和 |
| `ts_rank(x, n)` | `x[t]` 在窗口内的百分位（0–1） |
| `ts_zscore(x, n)` | 窗口 z-score；`std=0` 返回 `null` |
| `ts_corr(x, y, n)` | 窗口相关系数；`n<3`、任一方差为 0、窗口含 null 返回 `null` |

窗口必须完整：任一时间序列函数在窗口内含 `null` 时返回 `null`，不自动跳过/缩短；
需要容忍缺失时先显式 `fill_null`。`ts_std(x,1)` 因样本标准差无定义返回 `null`。
`ts_rank` 全同值返回 0.5。

### 4.4 截面与数学函数

| 函数 | 语义 |
|---|---|
| `abs(x)` / `sqrt(x)` / `log(x)` / `exp(x)` | 数学函数；非法输入 `null` |
| `sign(x)` | `-1/0/1` |
| `min(a,b,...)` / `max(a,b,...)` | 至少 2 个参数 |
| `clip(x, lo, hi)` | 截断到 `[lo,hi]` |
| `rank(x)` | 当日截面百分位 0–1；跳过 `null`；全同值返回 0.5 |
| `zscore(x)` | 当日截面 z-score；`std=0` 返回 0 |
| `winsorize(x, p)` | 双侧 `p` 分位缩尾；`p∈[0,0.5)`；有效样本 <2 返回 null |
| `group_rank(x, category)` | 组内百分位 0–1；组内有效样本 <5 或分组值为 null 返回 null |
| `group_zscore(x, category)` | 组内 z-score；组内有效样本 <5、分组值为 null 或 std=0 返回 null |
| `if(cond, a, b)` | `cond=true` 取 `a`，false 取 `b`；`cond=null` → `null` |
| `is_null(x)` | 返回 bool |
| `fill_null(x, v)` | `x` 为 null 时返回 `v` |

`if` **惰性求值**：只求值被选中的分支；用于避免无意义除法/log。
`rank`、`zscore`、`group_*` 都是当日截面函数，不能用于时间序列窗口内。

### 4.5 最终归一化

`normalize` 默认 `rank`，v1 只允许：

| 值 | 语义 |
|---|---|
| `rank` | 当日截面百分位 → 0–100（并列取平均秩；全同值=50） |
| `zscore` | 当日截面 z-score 裁剪到 ±3，映射到 0–100（`50 + z/3*50`；`std=0` 时=50） |

不接受 `none`：自定义因子进入面板/评分后必须保持 0–100 契约。需要原始值时，
在 `factor_validate` 的 preview/stats 中看最终值，不另开 raw 模式。

## 五、字段注册表 v1

字段是版本化契约；新增字段必须升级 DSL 字段版本，不能静默改变含义。
当前 fieldRegistry=2：`volume` 统一换算为股（此前 v1 按各板块原始单位，跨板块不可比）；旧 artifacts 的 panel/scoring cache key 通过 `max(artifact.fieldRegistry, 2)` 自动失效。

**v1 支持子集（生产数据视图）**：`open/high/low/close/pre_close/volume/amount/return_1d/vwap`、
`roe/gross_margin/net_margin/debt_ratio/current_ratio/eps_growth/revenue_growth/revenue/net_profit`。
其余字段（估值/股息/市值/行业/board/is_st/operating_cashflow）保留在注册表词汇中，但静态校验返回
`UNSUPPORTED_FIELD`（不静默 null）；支持实现后再放开。

### 5.1 行情

| 字段 | 类型 | 说明 |
|---|---|---|
| `open` / `high` / `low` / `close` | number | 前复权（QFQ）价格 |
| `pre_close` | number | 前复权昨收 |
| `volume` | number | 成交量（统一换算为股，688 亦为股；不再使用“手”） |
| `amount` | number | 成交额（元） |
| `turnover` | number | 换手率 |
| `return_1d` | number | `close/pre_close - 1` |
| `vwap` | number | 当日成交均价；无数据为 null |

### 5.2 基本面

| 字段 | 类型 | 说明 |
|---|---|---|
| `pe_ttm` / `pb` / `ps_ttm` | number | 估值；亏损时 `pe_ttm=null` |
| `roe` / `gross_margin` / `net_margin` | number | 比率，0.15 表示 15% |
| `debt_ratio` / `current_ratio` | number | 负债率/流动比率 |
| `eps_growth` / `revenue_growth` | number | 同比增速，0.12 表示 12% |
| `dividend_yield` | number | 近 12 个月已除权现金股息率（v1 未实现 → `UNSUPPORTED_FIELD`） |
| `market_cap` | number | 原始收盘价（非 QFQ）× 截至 asOf 的流通/总股本；缺股本时 null |
| `revenue` / `net_profit` / `operating_cashflow` | number | 最新可用财报值 |

### 5.3 分组/状态

| 字段 | 类型 | 说明 |
|---|---|---|
| `industry` | category | 优先取当日/最近历史行业快照；无 PIT 来源时 null，不用当前行业回填 |
| `board` | category | `StockInfoIndex` 的 asOf 身份；无快照时 null |
| `is_st` | bool | `StockInfoIndex` 的 asOf 身份；无快照时 null |

所有字段按 `asOf` 截断：财报按公告日/出版滞后，行情按交易日；不得使用未来数据。
字段缺失为 `null`，不得用 0 冒充。

**v1 生产数据视图的字段子集**：价格/成交量/成交额/`pre_close`/`return_1d`/`vwap`、
ROE/毛利率/净利率/负债率/流动比率/营收/净利/增长率已实现；`pe_ttm`/`pb`/`ps_ttm`/
`dividend_yield`/`market_cap`/`turnover`/`operating_cashflow`/`industry`/`board`/`is_st`
暂不作为可用字段（校验返回 `UNSUPPORTED_FIELD`）；示例已改用已支持的 `net_margin`。
`factor_validate` 遇到未实现字段应返回 `UNSUPPORTED_FIELD`，不能静默当无数据。

## 六、因子身份与版本

```text
id        = [a-z][a-z0-9_]{1,63}        # 用户可见 slug
ref       = custom:<id>@<version>       # 稳定引用
version   = 从 1 开始的整数
```

- 当前 `factor_create` 只创建初始版本；已存在非 DELETED/PURGED 的 id 返回 `CONFLICT`。后续版本用 `POST /api/factors/{id}/versions` 创建（一次一个 draft）。
- 源码按 UTF-8 读取、行尾统一为 LF 后计算 `sha256`，写入 `sourceHash`；
  除此之外不改变空白/大小写，保证可审计。
- 同一 `id` 的已发布版本不可修改；修改必须通过 `/versions` 创建新版本，旧版本保持 pinned 可用。
- 状态机由 DSL 注册表统一管理（`draft → validated → published → deprecated → retired`）；
  本切片只产生 `draft`，完整迁移/废弃/清理见 [dsl-lifecycle.md](dsl-lifecycle.md)。
- 版本分配在 `FactorStore` 内加锁/CAS，禁止并发创建出同版本；已有 id 的
  新建冲突返回 `CONFLICT`，不自动覆盖。
- 存储：`DataLayout.factorsDir()/custom/<id>/v<version>.json`，包含源码、元数据、
  `sourceHash`、作者、时间；文件 0600。

## 七、工具合同

### 7.1 通用约定

- 工具名蛇形；参数是 JSON 对象；成功/失败都返回 JSON 文本。
- 成功：`{"ok":true,...}`；失败：`{"ok":false,"error":{...}}`。
- 失败映射到现有 `ToolErrorKind`，不新增枚举：
  - 语法/类型/字段/参数错误 → `INVALID_ARGUMENT`
  - 超时 → `TIMEOUT`
  - 资源繁忙/排队超时 → `RESOURCE_BUSY`
  - 无数据 → `NO_DATA`
  - 内部异常/未知 → `OTHER`
- `factor_create` 的 `CONFLICT` → `INVALID_ARGUMENT`，`STORE_ERROR` → `OTHER`
- `factor_create` 是写操作，但只存**不可执行的 draft**（静态解析，不读行情、不参与评分/回测）；
  `autoAllow` 放行，不再 `alwaysAsk`。`sourceHash` 在工具结果与审计中返回，不承诺新增卡片字段。
- `factor_validate` 是只读操作、无副作用；owner 经 `autoAllowHeavy` 放行，不再因 `HEAVY`
  触发 ASK（`HEAVY` 仍保留并发限流）。
- `alwaysAsk` 语义与现有 `ToolRuntime` 一致：AUTO、会话记忆、owner autoAllow 不能绕过；
  用户显式 ALLOW 仍可放行。若需要“绝对不可放行”，必须另行修改权限策略。

### 7.2 `factor_create`

**用途**：保存一个因子草稿。只做解析 + 静态校验，不读取行情、不执行求值。

| 参数 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | string | 是 | slug；必须与 DSL 的 `factor <id>` 一致 |
| `name` | string | 是 | 中文/英文显示名，1–80 字符 |
| `description` | string | 否 | 1–500 字符 |
| `source` | string | 是 | DSL 源码，≤64 KiB |
| `tags` | string[] | 否 | 最多 10 个，每个 1–32 字符 |

请求示例：

```json
{
  "id": "low_vol_quality",
  "name": "低波动质量",
  "description": "低波动 + 盈利质量",
  "source": "factor low_vol_quality { ... }",
  "tags": ["lowvol", "dividend"]
}
```

成功：

```json
{
  "ok": true,
  "factor": {
    "id": "low_vol_quality",
    "ref": "custom:low_vol_quality@1",
    "version": 1,
    "status": "draft",
    "sourceHash": "sha256:...",
    "warnings": []
  }
}
```

失败：

```json
{
  "ok": false,
  "error": {
    "code": "PARSE_ERROR",
    "message": "expected ';' after value expression",
    "line": 8,
    "column": 18
  }
}
```

`factor_create` 不返回完整源码；需要读取时用 `factor_get`。

### 7.3 `factor_validate`

**用途**：对 DSL 做解析/类型检查，并在历史样本上求值，返回覆盖率和分布。
不保存、不发布。

| 参数 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `source` | string | 二选一 | 直接校验未保存源码 |
| `factorId` | string | 二选一 | 已保存的 `id` 或 `custom:id@version` |
| `params` | object | 否 | 覆盖 DSL 参数默认值；只允许声明的参数 |
| `start` | string | 是 | `YYYY-MM-DD`，包含 |
| `end` | string | 是 | `YYYY-MM-DD`，包含；不得晚于最近已收盘交易日 |
| `codes` | string[] | 否 | 最多 50 个；缺省按流动性抽样 |
| `universe` | string | 否 | 默认 `CN`；v1 只支持 `CN` |
| `maxRows` | int | 否 | 默认 20000，上限 50000；限制 preview 条数并触发 `ROW_LIMIT` warning（统计仍基于全部有效行） |
| `horizons` | int[] | 否 | 可选研究验证 horizons（1..120 个交易日，如 `[5,20]`）；给出时报告增加 `research.byHorizon` |

`source` 与 `factorId` 恰好提供一个；同时提供返回 `INVALID_ARGUMENT`。
`factorId` 不带版本时取最新版本。`start`/`end` 最多跨 250 个交易日；
`end` 不得是未来日期；未知 `codes` 记为 warning，不阻断其他代码。

成功（校验执行完成，`valid` 表示数据是否可用）。`stats`、`preview` 输出的是
**归一化后的最终值**；`summary.coverage` 也按最终非 null 值计算：

```json
{
  "ok": true,
  "valid": true,
  "sourceHash": "sha256:...",
  "ast": {
    "nodes": 42,
    "depth": 7,
    "maxWindow": 60,
    "minHistory": 120
  },
  "summary": {
    "codes": 50,
    "dates": 40,
    "rows": 1980,
    "coverage": 0.973,
    "nulls": 54,
    "minHistory": 120,
    "normalize": "rank"
  },
  "stats": {
    "min": 0.0,
    "p25": 22.1,
    "median": 51.4,
    "p75": 78.9,
    "max": 100.0,
    "mean": 50.2,
    "std": 18.7
  },
  "evidence": {
    "level": "descriptive",
    "sufficientForResearch": true,
    "yearStability": [
      {"year": "2025", "dates": 40, "codes": 50, "rows": 1980,
       "coverage": 0.973, "mean": 50.2, "std": 18.7}
    ],
    "rankPersistence1d": 0.81,
    "caveats": [
      "仅样本内描述统计：尚未计算远期收益 IC、分层收益、换手与样本外验证，不代表因子有效"
    ]
  },
  "preview": [
    {"code": "600519", "date": "2025-01-02", "value": 63.4}
  ],
  "warnings": [
    {"code": "LOW_COVERAGE", "message": "3 个股票覆盖不足 60%"}
  ],
  "errors": []
}
```

`evidence` 是只读描述性证据：`yearStability` 按年给出样本/覆盖率/均值/标准差；
`rankPersistence1d` 是相邻交易日截面的 Spearman 秩相关均值（≥20 个共同代码才计算）。
`sufficientForResearch` 仅为经验门槛（覆盖率≥60%、≥60 个交易日、≥20 个代码），
**不等于预测有效**；默认不计算前瞻收益，`caveats` 会明确写出；不要把 `valid=true`
当成立即发布/回测有效的结论。

传入 `horizons` 时，报告增加 `research`：
- `level=research`、`method=forward_return_rank_ic_quantile_turnover`、`tests`（`horizons.size()*7`）、多重检验/成本/样本内 caveats；
- `byHorizon["5"]`：`icDays`/`skippedDates`、`rankIcMean`/`rankIcStd`/`icir`、
  `positiveIcRatio`、`quantileMeanReturns[5]`、`topMinusBottom`、`monotonic`、
  `turnoverTopQuantile`、`yearStability[]`、`flags`（如 `no-forward-data`/`small-sample`）。
  IC 是每个交易日截面 Spearman(factor, 未来 h 日收盘收益)，forward 收益用 provider 的
  后复权 close 计算；future 日期不足的日期跳过并在 skippedDates 计数。
- 该证据仍是**样本内研究**：没有样本外验证，未计交易成本/涨跌停不可成交，未做多重检验校正，
  不应把单一高 IC 当作发布依据。

校验失败但已成功执行（例如样本无数据）：

```json
{
  "ok": true,
  "valid": false,
  "sourceHash": "sha256:...",
  "summary": {"rows": 0, "coverage": 0.0, "nulls": 0},
  "stats": null,
  "preview": [],
  "warnings": [],
  "errors": [
    {"code": "NO_DATA", "message": "样本区间没有可用行情"}
  ]
}
```

语法/类型/字段/参数错误则 `ok:false`，`error.code` 取：

- `PARSE_ERROR`
- `TYPE_ERROR`
- `UNKNOWN_FIELD`
- `UNKNOWN_FUNCTION`
- `UNKNOWN_PARAM`
- `PARAM_OUT_OF_RANGE`
- `LIMIT_EXCEEDED`
- `INVALID_DATE_RANGE`
- `INVALID_ARGUMENT`

`factor_create` 额外返回：

- `CONFLICT`（id 已存在且不是新版本流程）
- `STORE_ERROR`（因子库写入失败）

### 7.4 配套只读工具（同批实现）

| 工具 | 参数 | 返回 |
|---|---|---|
| `factor_get` | `{factorId, version?}` | 元数据 + 源码 + `sourceHash` + 状态 |
| `factor_list` | `{status?, tag?, limit?}` | 摘要列表；默认 20，上限 100 |

两者 `readOnly`、`LIGHT`、无审批。`factor_get` 设 `maxOutputChars=80000`，
避免 64 KiB 源码被默认 20k 输出上限截断；`factor_list` 用默认 20k。

## 八、实现位置

- DSL 词法/语法/类型检查/求值器：`free-harness-strategy` 的 `factor.dsl` 包；
  只依赖 market 的 K 线/财报读取接口和 kernel 的存储/JSON 原语。
- `FactorStore`（draft/sourceHash/版本）：`free-harness-strategy`。
- `FactorLabAbility`：`free-harness-app` 的 `app.factor`，由 `BacktestModule` 贡献；
  `ChatAgent.SPEC.abilityIds` 选择它。
- 不把 DSL 放进 `free-harness-agent`：Agent 框架只提供 Ability/ToolDef/审批/资源治理，
  不感知因子语法。

## 九、Agent 接入

新增 Ability：

```text
id: factor-lab
title: 因子实验室
whenToUse: 用户要设计、检查、保存或管理自定义因子表达式时
tools:
  factor_create   (WRITE, LIGHT, autoAllow: 只存 draft)
  factor_validate (READ,  HEAVY, autoAllowHeavy)
  factor_get      (READ,  LIGHT)
  factor_list     (READ,  LIGHT)
```

生命周期写操作（publish/deprecate/retire/purge）不放进普通 chat，见
[dsl-lifecycle.md](dsl-lifecycle.md)。

- `ChatAgent.SPEC.abilityIds` 增加 `factor-lab`；普通对话即可设计，draft 保存免审批（不可执行）。
- 本设计选择 **chat 增加 4 个工具**：工具面从 81 → **85**；E2 的 factor-run 再增至 **89**。实现时必须同步
  `AbilityRegistryDiagnosticTest`、AGENTS/ChatAgent 注释与 `/api/tools` 计数。
- 若后续担心 chat 工具面膨胀，可改为独立 `factor-engineer`，chat 只留
  `factor_validate`/`factor_list`（2 个，81→83）；这是备选，不是本稿默认。
- `ToolDef.alwaysAsk=true` 不可被 AUTO/记忆/owner autoAllow 绕过（用户显式 ALLOW 仍可放行，见 7.1）。
- `factor_validate` 无副作用，owner `autoAllowHeavy` 已放行（HEAVY 只限并发）；工具审计只存 `sourceHash` 与长度，不存源码全文。
- 工具结果只返回摘要/预览，不把整段源码回灌 system prompt。

## 十、求值与数据管线

```text
factor_create
  → parse → static check → save draft

factor_validate
  → parse (or load draft)
  → resolve fields/functions/params
  → build data plan (asOf, maxWindow, codes)
  → load snapshot (KLineStore / FundamentalsStore)
  → evaluate per date: time-series per code, then cross-section
  → normalize
  → stats/warnings
```

- 求值在宿主进程内，但只执行白名单 AST；**不调用 shell、不加载用户类、不反射**。
- 截面函数按 `date` 分组；时间序列按 `code` 分组；两者不混用。
- `factor_run` 已在 E2 接入异步 job（E5a 批算上限 6000 个代码，日期按 50 个交易日分批；显式 codes 可限定）；`screen_factor` 已接 `CustomScreenService`。
- 自定义评分已经接入 `BatchScoreEngine`/`CustomScreenService`/`ScoringSignalProvider`（E5a–E7）；`CustomFactorPanelStore` 的面板 key 为
  `sourceHash + version + dslVersion + fieldRegistry + paramsHash + universe + dataRevision`。当前 draft
  **不可被评分/回测引用**，Agent 不得向用户承诺“已可用于评分”。

## 十一、资源与安全限制

- 源码 ≤64 KiB，AST ≤256 节点、深度 ≤32，参数 ≤16 个
- 窗口 ≤250，`min_history` ≤400；未声明 `min_history` 时取 `maxWindow + 5`
- `factor_validate` 最多 50 个代码、250 个交易日；默认 maxRows=20000（上限 50000，限制 preview 并
产生 `ROW_LIMIT` warning，统计基于全部有效行）；draft 校验覆盖率阈值 `MIN_VALIDATE_COVERAGE=0.6`
仅用于 `LOW_COVERAGE` warning（本工具只读，不改变状态）。
- 单次求值超时 120s；超时返回 `TIMEOUT`，不部分写库
- 不允许字符串拼接、动态字段名、文件/网络/环境变量访问
- 不允许在 `factor_create` 时执行数据求值；保存是纯静态操作
- 不接受二进制/压缩包；`source` 只接受 UTF-8 文本

## 十二、实现前契约测试清单

冻结稿进入实现前，先补这些失败用例：

- 文法：`not a == b` 必须解析为 `not(a == b)`；`a < b < c` 必须报 `PARSE_ERROR`
- 解析：缺 `value`/重复 `value`、`factor` id 与 `id` 参数不一致、未知字段/函数/参数
- 类型：bool 参与算术、category 参与时间序列、`if` 条件非 bool
- 空值：`and/or/not` 三值表；窗口含 null 返回 null；`ts_std(x,1)` 为 null；
  `ts_corr` 零方差为 null；截面样本 <20 为 null
- 归一化：rank/zscore 全同值/空样本；最终值始终 0–100
- 工具：`factor_create` 纯静态、无数据读取；`factor_validate` 无副作用，HEAVY 由
  `autoAllowHeavy` 放行（只限并发）；错误码映射到现有 `ToolErrorKind`
- 安全：源码不进日志/审计正文；`factor_get` 64 KiB 源码不被默认 20k 输出上限截断
- Agent：chat 工具面 81 → 85，E2 factor-run 后为 89；`AbilityRegistryDiagnosticTest` 同步更新

## 十三、非目标与后续

明确不做（边界）：

- 任意 Python/JS 脚本（需要 D2e Sandbox，另行设计）
- 因子市场/公开分享/自动发布
- 多租户认证与账户级授权（D13，单用户本地模型）

已落地（E1–E8，2026-12-16）：

1. `factor_run` + 自定义因子面板（E2/E5a）
2. `StrategySpec` + `StrategyRegistry` 版本化/生命周期/GC（E6–E8）
3. 自定义 profile 接入评分/单策略/多策略回测（E3/E5b/E5c/E7）
4. 只有确实需要任意脚本时，才引入 D2e Sandbox（当前不排期）
