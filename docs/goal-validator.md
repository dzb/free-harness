# 目标达成验证器（Goal Validator）

`goal_update(status=achieved)` 的达成闸门：先跑一次项目验证命令，通过才落 `achieved`；
失败/超时/无法判定一律 fail-closed——目标 `status`/`version` 保持不变，工具返回原因。

## 开关（双层，默认都关闭）

| 层 | 键 | 默认 | 说明 |
|---|---|---|---|
| 全局 | `goal.validator.enabled` | `false` | 关闭时 `goal_validate(enabled=true)` 直接报错，达成闸门整体跳过 |
| 全局 | `goal.validator.root` | 空（= `user.dir`） | 验证根目录；`cwd` 只能是它内部的相对路径 |
| 全局 | `goal.validator.concurrency` | `1` | 全局并发槽位（Semaphore） |
| 每目标 | `validation.enabled` | `false` | 随 `sessions/goals/{sid}.json` 持久化 |

## 配置（`goal_validate` 工具，写 + alwaysAsk）

- `enabled`（必填）、`kind=test|build`、`cwd`（相对）、`timeout_seconds`（30–600，默认 300）
- 全局关闭时不能开启
- `goal_get` 返回 `validation`（含 `lastStatus/lastDetail/lastCheckedAt/lastDurationMs`）

## 预设命令（不接受任意 shell）

| 项目文件 | test | build |
|---|---|---|
| `jeno.toml` | `jeno test` | `jeno build` |
| `pom.xml` | `mvn test` | `mvn -q -DskipTests compile` |
| `build.gradle(.kts)` | `gradle test` | `gradle compileJava` |
| `package.json` | `npm test` | `npm run build` |
| `pyproject.toml` / `setup.py` | `python3 -m pytest` | `python3 -m compileall -q .` |

未知项目 fail-closed。`ProcessCommandRunner` 用参数列表（无 shell），cwd realpath 必须在
root 内；超时 destroyForcibly 整棵进程树；输出只保留尾部 500 字符；环境变量过滤
`*KEY/*TOKEN/*SECRET/*PASSWORD/*CREDENTIAL/*AUTH`，保留 PATH/HOME/JAVA_HOME/LANG/TMPDIR。

## 单飞与结果

- 全局 Semaphore + 每会话防重入；重复验证返回“上一次验证仍在运行”
- `last*` 写回 validation（写失败只告警，不放宽判定）
- 自动推进提示词要求：验证失败按原因修复后重试，不要绕过

## 边界

- 只在目标当前为 `pursuing` 时触发；paused/blocked 直接 achieved 仍由状态机拒绝
- 失败/超时不写任何 goal 字段（包括 progress），避免“假装完成”
- 验证器本身不做网络/模型判断，只跑本地测试/构建命令
