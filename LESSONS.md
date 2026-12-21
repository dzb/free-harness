# LESSONS — 工程教训

> 每条规则都有本仓的真实事故与排查背景（有的反复踩了三次）。规则按类归组、只写现状结论；
> 事故时间线不在此记录（git 与 CHANGELOG 已有）。新教训按类追加。

## 构建与打包

1. **uber jar 里的兄弟模块类来自 workspace 的 `target/classes`，不是刚发布的 jar。**
   改了某模块却只跑 app 的 `jeno package --uber`，打进去的可能是旧 classes。铁律：
   **打 uber 前先在仓库根 `jeno build`**（build-frontend.sh 已固定先跑 `build.sh`）。
2. **单模块构建吃的是 workspace 兄弟模块的 classes。** 改了上游模块要先在根 `jeno build`，
   否则下游单模块编译/测试链接的是旧的 `target/classes`（jeno 会提示 local checkout）。
3. **jar 里的类新旧，唯一可靠证据 = 解压出 class 文件再 `javap` 比对方法体。** 两个坏方法
   都在本仓产生过误判：`unzip | javap /dev/stdin` 管道（静默失败）；jar entry 时间戳
   （它是**类文件的编译时间**，不代表 jar 打包时间，更不代表内容新旧）。
3b. **依赖升级（SNAPSHOT→正式版）后，增量编译会留陈旧字节码。**
   未改动文件不重编——链接的还是旧签名，编译"全绿"；测试/runtime 一跑就
   `NoSuchMethodError`。升级依赖版本后第一步必须是 **`jeno clean && jeno build`**：
   让真断裂一次性现形，而不是逐个测试类撞出来（2026-11-17 freeway 2.0.0
   适配：首次增量编译假绿，clean 后 45 处 EventBus 改名一处不漏）。jeno 下对应
   命令是 `jeno clean && jeno build`（`jeno clean` 只删本模块 target/）。

## 退出码与管道

4. **管道之后 `$?` 是管道最后一个命令的退出码。** `jeno build | tail -1` 之后的
   `$?` 恒 0——编译失败被静默吞掉（usage 排查因此多绕数轮）。验证构建结果用
   `${PIPESTATUS[0]}` 或 `set -o pipefail`。
5. **过滤管道输出为空 ≠ 成功。** `grep -v | head` 把编译错误和正常安静都变成空输出；
   先想清楚"预期输出是什么、什么算失败"，再决定怎么接管道。

## 代码考古的陷阱

6. **内部类是独立 `.class` 文件。** `javap ChatHandlers.class` 看不到
   `ChatHandlers$ChatStream` 及其匿名类的方法——"外层类里没看到新方法" ≠ 代码没编译进去。
   先 `ls` 内部类文件，再对准验证。
7. **验证用的 grep 模式先自证。** `grep "onUsage(u)"` 匹配不上
   `onUsage(com.jujin...LlmUsage u)`——模式写歪会得出"代码不存在"的假结论。精确匹配
   构造器/方法时用完整描述符（`..."(Lcom/.../LlmUsage;)V`）。

## 进程与实例管理

8. **常驻 Java 进程用 run_in_background 任务起**，不用 shell `&` + setsid 变戏法：
   wrapper 进程被回收会带走或留下混乱状态，`$!` 拿到的可能是 wrapper PID 而非 JVM PID。
9. **杀进程精确匹配 JVM 命令行**（`grep "[j]ava -XX"`）；`pgrep -f` 会匹配到自己的
   bash wrapper——漏杀导致**双实例并存同写数据目录**（SQLite 竞争、http.port 互相覆盖）。
   杀完必须 `ps` 确认归零。
10. **重启后必须验证实例身份**：http.port 的 mtime 是新写的、`ps lstart` 是刚启动的。
    旧实例幸存时所有 E2E 结果都不可信——usage 排查一半时间耗在"测的还是旧实例"上。

## 诊断方法

11. **排查绕圈超过两轮就立原子回路**：install → package → javap 校验关键类 → 杀净 →
    重启 → 探针测试，每个环节硬检查退出码与产物（atomic 脚本模式）。分散命令之间
    `.m2`/target/进程状态各自漂移，靠 timestamp 考古会越绕越深。
12. **运行时探针优先于字节码考古。** 关键变量打一条日志（`report.usage=null`）直接把断点
    钉在映射层，比反复 javap 快一个量级。探针用完即删，不留残留。
13. **E2E 前先明确期望路由。** 裸 6 位代码 → 诊股、股票名 + "怎么样" → 诊股——测试消息
    选错路由，测的根本不是目标功能（首轮多轮上下文测试，两轮都进了 PM 诊断跑了
    270 秒，远超 curl 窗口）。

## 数据口径

21. **跨源量纲必须按板块实测，不能一刀切。** 新浪 volume 主板/创业板按股（库内按手，
    /100），但**科创板 688 与腾讯库内同为股级**——统一 /100 会被量纲校验 100 倍拒绝
    （115 只全拒的真实事故）。分板块断言 + live 契约测试（SinaKLineClientLiveTest）
    钉住三种口径。
22. **锚点一致性靠校验闸，不靠源信任。** 替代源写入前必须过重叠区校验（OHLC 0.1% +
    量纲），不过就留待主源——宁缺勿污染是 raw+factor 架构的前提。

## 设计不变量

14. **无状态关键字分类器必须有有状态兜底。** 裸关键字（"风险/设置/期限"）会劫持普通
    讨论（实测："报告里批价和风险分别是什么"被劫进画像引导）；路由错了要有确定性回落
    （无在途引导会话的画像意图一律回落对话）——只改词表治标不治本。
15. **确定性行为放代码，不放 prompt。** 附件假数据场景 agent 用工具核验拒绝盲信
    （数据免疫真实生效）、越权工具 PermissionEngine 拦截、预算分层兜底——prompt 劝阻
    不可依赖。
16. **本地视图与服务端真源必须同断。** 消息编辑/删除类操作，前端 splice 与后端截断要在
    一个事务语义里完成；截断失败则中止前端流程（防刷新复活被删数据）。
17. **大内容不落会话真源。** 附件内容只在轮内注入（可跨轮窗口续注入 + 预算衰减），
    历史里只留名称行——会话文件不膨胀，compaction 不受大块冲击。
18. **模块依赖方向用中性值守护。** diagnosis 不能 import app——跨层传参用 dataUrl
    列表/字符串等中性值，不让宿主类型倒灌进被依赖层。
19. **id 拼接文件名必须入口守卫 + 归属校验。** `safeName` 白名单（会话/附件/用户名同款）
    + 跨用户访问 404——路径逃逸与越权读写都在入口拦。
20. **prompt 前缀稳定性要有仪表盘。** usage 事件携带 cache 命中率（实测基线 98-99%）：
    前缀漂移会立刻反映在命中率上——改 prompt 后看一眼就知道有没有打穿缓存。

## 编码与文本处理

23. **抓取解码的判定链必须多于"响应头"。** 2026-11-22 实机：新浪财经个股页
    `content-type: text/html` 不带 charset、页面实为 GBK，而 `detectCharset` 只看响应头
    → 正文满屏 `���o5�(688825)`。正确链：header → BOM → **HTML meta（前 2KB 按 Latin-1 扫，
    `<meta charset>` 与 `<meta http-equiv content=...charset=>` 两种写法都覆盖）** → UTF-8 默认。
    补上 meta 这一层就把该页治好了——**不是靠猜**。

24. **兜底启发式会把二进制"救"成假成功。** 同一套启发式（UTF-8 解出大量 U+FFFD → 换 GB18030
    重解，取替换字符少的一侧）在 `mem.gov.cn` 上遇到的是 **gzip 字节**：两种编码都是垃圾，
    GB18030 恰好更少，于是日志写 `来源=heuristic-redecode`、看起来"识别成功"，实际正文
    1373 个 `�`。规则：**启发式的前提是"这是文本、只是编码猜错了"**——二进制/压缩字节
    必须先跳过（控制字节占比 > 2% 或 gzip 魔数 `1f 8b`），且要打 WARN 而不是静默切换。
    "看起来在保护你"的机制比直接报错更危险。

25. **抓取器必须自己解压，不能指望服务器尊重 Accept-Encoding。** `mem.gov.cn` 无视请求头
    一律回 gzip：不解压 → 压缩字节被当文本 → 垃圾正文 + 标题回退成 URL。按
    `Content-Encoding` 解，并**按魔数兜底**（头部缺失时靠 `1f 8b`）；解压后仍受体积上限约束
    （防 zip bomb）。修复后同页：标题正确、0 替换字符、172ms。

26. **String 截断按码点，不按 char。** `substring(0, N)` 切在代理对中间会留孤立代理，
    渲染成 `�`（中文正文夹 emoji 很常见）。用 `codePointCount` + `offsetByCodePoints`。
    同理：只在**末尾**剥 U+FFFD——中间的是真实解码损坏，抹掉会让正文"看起来完整"，
    比留一个 `�` 危险。

## 错误可见性

27. **未知 `/api/**` 路径绝不能落到 SPA fallback。** 静态挂载的 spaFallback 对"末段不含点"
    的路径一律回 **200 + index.html**；前端 `res.json()` 解析失败被 catch 吞掉，界面表现成
    **空数据**。真实后果：诊断历史接口少注册了很久，页面静默空白，没人发现。
    修法：过滤器在分发前查 `RouteIndex.methods(path)`——一个方法都没注册 → JSON 404；
    注册过但方法不对 → 留给服务器出 405（不抢语义）。
    附注：通配路由走不通，框架的路由 trie 禁止在已有字面量子节点下注册通配参数。

## 审计与清理

28. **审计看不出"调一次要多久"。** `/api/backtest/batch/{market}/csv`（2026-11-23 已删除）在
    "零调用路由"清单里看着只是没人用；真接上 UI 才发现它对自选股**逐只、逐交易日**跑诊断回放
    （10 只 × 20 个交易日 ≈ 200 次 LLM 调用），20 秒连响应头都拿不到。
    删或接线之前先问：**它慢吗？**

29. **死代码必须两路交叉 + 人工过一遍。** 语义审计漏动态调用点，机械引用计数漏反射/序列化：
    `ChatSessionStore.SessionInfo.messageCount` Java 侧零引用但前端在读（Jackson 字段）；
    `DiagnosisResult` 19 参构造被判"零调用"，实际 `DiagnosisGraph:375` 在用。
    规矩：**两路都标死的才删，单路标死的必须 grep 复核**。

## 类型与契约

30. **`any` 不是宽松，是把错误藏起来。** 把 `apiGet<T = any>` 的默认值改成 `unknown` 之后，
    编译器立刻点名三处"把已解析 JSON 当 fetch Response 用"的调用（`.ok` / `.json()`）——
    对应的三个按钮（手动触发任务、数据就绪卡片、提案批准/拒绝）**从未成功过**，
    但一直"看起来正常"。收窄类型时**不要顺手删 `?.` / `??` 兜底**：类型是编译期的，
    兜底是运行期的。

## 布局与状态

31. **易失状态与持久状态不能混在一个目录。** `runtime/` 里同时躺着 `http.port`（进程死就该消失）
    和 `boot.json`、深补水位线、熔断状态（跨重启必须保留）。整目录搬进
    `XDG_RUNTIME_DIR`（tmpfs）会让重启后重新走首启、深补从零开始、熔断记忆清零——
    四个功能静默坏掉。拆两个 accessor：`ephemeralDir()` 只放 port/pid，`runtimeDir()` 保持持久。

## 协作与变更

32. **共享工作区里 `git reset --hard` 会吞掉当前分支上的提交。** worker 提交完一单、为下一单
    在同一 worktree 里 reset 到 origin/main，分支指针被移走、提交成了孤儿
    （只能靠 `git cat-file` + `git branch -f` 抢回来，gc 之后就真丢了）。
    规矩：**改完先 push，再开下一个任务**。
33. **前端源码改动必须同步提交 `resources/frontend/**`。** 它被提交进仓库并被 CI 比对哈希
    （dist vs resources），只 build 不提交会让 artifact consistency 变红；同步时先 `rm -rf`
    再 `cp -r`，否则残留旧哈希资源。
34. **测试环境的不确定性本身就是 bug。** TUI 用例偶发"拿到空输出"：`TerminalBuilder.dumb(true)`
    仍可能挑中 `PosixPtyTerminal`，输出写进 pty 而非测试的 `ByteArrayOutputStream`
    （system-err 里能看到 `Stream Closed at PosixPtyTerminal.pumpOut`）。直接
    `new DumbTerminal(...)` 才确定。同类：spinner 线程没人停会跨用例乱写——
    **线程的收尾比断言更容易先失效**。
35. **指标别做成恒等于配置值。** "预算耗尽时停在 turn=N" 的直方图恒等于 maxTurns
    （只有末轮/死线才会耗尽），零信息。要回答"8 轮够不够"，得看三件事：
    **正常结束的轮次分布**、**末轮仍想调工具的计数**、**靠收尾指令勉强答完的计数**。

## 凭据与输入

36. **用户粘贴的密钥可能带终端括起粘贴序列。** `SEARCH_API_KEY` 实际存成
    `ESC[200~ + key + ESC[201~`（46 字符，真 key 35），请求头变成 `Bearer ...201~` → 401，
    对外表现是"搜索后端不可用 / header 配置错误"。**写入与读取两侧都要清洗控制字符**，
    读取侧尤其必须——老用户的 config 已经是脏的，只保护写入救不了他们。
    告警只报长度（`原长 46 → 清理后 35`），绝不打印 key。

## 多平台（Windows）运行与测试

37. **Windows 上不能直接 `CreateProcess` 执行 `.sh`（WinError 193）。**
   Java `ProcessBuilder` 跑脚本、Python `subprocess.run([str(script)])` 都会把 shell 脚本
   当成 exe 启动失败。测试与工具调用必须显式走 `bash script.sh`（`shutil.which("bash")`）；
   Git Bash 下传给 shell 的路径用 `/` 形式（`Path.as_posix()`），不要把含反斜杠的
   Windows 路径直接拼进 shell 命令或 stub 脚本。
38. **Windows 路径进 JSON 必须由序列化器转义，不能字符串拼接。**
   测试里 `"{\"cwd\":\"" + path + "\"}"` 在 Windows 上会产出 `C:\...` 中的 `\U`/`\t`
   非法转义，JSON 解析直接返回 parse error（ACP 18 个用例、Goal 校验 1 个用例同因）。
   所有动态字段走 `JsonUtils.toJson(value)`；同理 PATH 等环境变量在 Git Bash/MSYS 下会被
   转成 POSIX 形式（`C:\...;...` → `/ucrt64/bin:/usr/bin:/c/...`），断言不要做原始字符串
   相等，改为验证标记路径条目保留或经格式判定后再比较。
39. **Windows 文件句柄阻止临时目录清理；测试必须显式关闭资源。**
   - `@TempDir` 清理时报 `DirectoryNotEmptyException` / `WinError 32`：SQLite `Database`、
     JDBC `Connection` 仍打开。测试创建的 `Database` 要在 `@AfterEach`/`finally` 关闭；
     Python `with sqlite3.connect(db) as con:` **只提交不关闭**，要包一层显式
     `commit/rollback + close()` 的上下文管理器。
   - 这同样适用于并发异步任务：等任务终态（active=0）后再关 DB，否则后台线程仍持句柄。
40. **Windows `ATOMIC_MOVE + REPLACE_EXISTING` 会偶发 `AccessDeniedException`。**
   即使单线程快速连续原子替换同一文件也会触发（杀软/索引器/文件系统瞬时占用）；
   并发 read-modify-write 用例会随机失败。`AtomicWrite.moveInto` 对
   `AccessDeniedException` 做短暂指数退避重试（有限次数），仍失败则原样上抛保持
   fail-closed；非瞬时错误不扩大重试范围。POSIX 下的只读目录失败注入仍会快速失败。
41. **POSIX API 不是跨平台前提，能力探测后再断言。**
   - `Files.getPosixFilePermissions` / `setPosixFilePermissions` / `PosixFileAttributeView`
     在 Windows 抛 `UnsupportedOperationException`；权限断言用
     `FileSystems.getDefault().supportedFileAttributeViews().contains("posix")` 守卫，
     只在支持时断言 0600，不要整个用例 `assumeTrue(posix)` 把业务测试变成 skip。
   - 故障注入优先用跨平台文件系统障碍，而不是 chmod：
     - 写失败：在 `AtomicWrite` 的 `<target>.tmp` 位置放**非空目录**（两个平台
       `deleteIfExists`/写入都会失败）；
     - 删除/移动失败：目标路径放非空目录；或 Windows 上对文件设 `dos:readonly`
       （`Files.setAttribute(path, "dos:readonly", true)` 会让 `deleteIfExists`/追加写抛
       `AccessDeniedException`，测试后恢复）；
     - 需要保留旧文件内容时，阻塞 tmp 路径而不是改目录权限。
42. **Windows `BasicFileAttributes.fileKey()` 通常为 null，依赖它的安全机制要有回退。**
   附件 TOCTOU 防护原先只在 fileKey 非空时比较，Windows 下替换检测失效，测试
   `assertNotNull(fileKey)` 失败。生产回退为 `size + lastModifiedTime + creationTime`
   指纹对象（POSIX 仍用原生 fileKey），`load` 与打开前后检查统一用同一 `fileIdentity`
   函数；旧 6 参构造仍允许 `null`（跳过该检查）。文档边界同步写明。
43. **Windows 的“只读文件”与 POSIX 不同，删除/改写行为要实测。**
   Windows 文件只读属性会阻止 `Files.deleteIfExists` 与 APPEND 写入（抛
   `AccessDeniedException`），但目录只读通常不限制创建子文件；因此不能把 POSIX
   “只读目录阻止写”直接照搬到 Windows。用路径障碍（非空目录）或 DOS 只读属性构造确定性
   失败，并在 `finally` 恢复，避免临时目录清理残留。
44. **构建/测试命令的平台入口要写清楚。**
   本机 Windows 下 `jeno` 是 `jeno.cmd`（bash 内 `./jeno` 不一定存在，用 `jeno`
   或 `cmd //c "jeno ..."`）；`jeno test` 不接受类名过滤参数，单模块测试要 `cd 模块 && jeno test`。
   跨平台验证前先确认 JDK/Node/Python 均为同一 shell 可见版本，避免“代码问题”实为环境差异。

45. **多平台入口用 `.sh`/`.ps1` 并存薄封装，不复制业务逻辑。**
   Unix/macOS/CI 继续以 `.sh` 为唯一真源；Windows 提供同名 `.ps1` 薄封装，仅解析 Git Bash
   （优先 PATH/从 git.exe 推导/常见 Git 安装路径，`HARNESS_BASH` 可覆盖），把脚本路径转为
   `/` 形式并原样转发参数与退出码到同目录 `.sh`。不要用 `.ps1` 替换 `.sh`，也不要在两套脚本里
   复制实现；Windows 原生调用若被 PowerShell 执行策略拦截，可用 `-ExecutionPolicy Bypass -File`
   或 `pwsh -File`。
