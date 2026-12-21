# 文件与密钥边界（D2d-3）

free-harness 是单用户本地平台；本切片的目标是防止**文件路径逃逸**和**密钥意外落日志/响应/审计**，
不是 OS 级沙箱。真正的隔离边界仍是进程账号与文件系统权限；D2e Sandbox 只在触发条件下启用。

## 文件路径边界

| 入口 | 规则 |
|---|---|
| chat 附件 | id 由服务端 UUID 生成；文件名去路径成分/白名单字符/限长；`attachments/{userId}` 经 realpath 校验，目录或附件文件的 symlink 一律拒绝 |
| DataPack 导入 | 只接受 `shared/market.db` 与 `shared/cache/**`；`..` 直接拒绝；解压后 realpath 必须仍在 staging/cache 内；ZIP Slip 不落外部 |
| 导出 | `sessionId`/`accountId` 走安全 id 校验；文件名固定 ASCII；不拼接用户输入路径 |
| 配置/数据目录 | 统一经 `DataLayout`；不把路径参数直接拼进 `Path.of` |

附件读取：`load` 用 realpath + `NOFOLLOW_LINKS` 校验并记录文件 `fileKey/size`（非 POSIX 且
`fileKey` 为空时回退为 size+mtime+ctime 指纹对象）；`extractText`/
`imageDataUrl` 通过一次 `Files.newByteChannel(READ, NOFOLLOW_LINKS)` 原子打开 channel 后流式读取
（20MB 上限），打开前后比对 fileKey，拒绝 symlink、路径替换与超限。该机制缩小 check→use 竞态窗口；
同一 OS 用户在 open 后直接原地改写同一 inode、或替换父目录再换回仍属于本机同用户权限范围，不在
进程内可完全消除的威胁模型内。

## 密钥边界

- `config.toml` / `mcp.json` 落盘 0600（POSIX；非 POSIX 文件系统保持默认）。
- `GET /api/setup` 只返回 masked key；`POST /api/setup/test` 不回显 key。
- `POST /api/tools/mcp/servers` 响应只返回 `name/type/url/enabled`，不回传
  `headers`/`env`/`args`/`command`；完整配置只写本地 `mcp.json`。
- `ToolAudit` 的 `reason` 在写入与查询两侧都经 `SecretRedactor`；审计仍不含参数/结果正文。
- `WebFetchService` / `DocumentKnowledgeIndex` 日志只打印 `scheme://host/path`，
  去掉 query/fragment/userinfo。
- `SecretRedactor` 覆盖 `Bearer`、`token/api_key/password/secret` 键值、`sk-` 前缀；
  是兜底而不是完整 DLP，业务代码仍不得主动把密钥写入日志或响应。

## 验证

- `FileSecretBoundaryPhaseD2d3Test`：附件 symlink 读/写、DataPack ZIP Slip、
  导出路径穿越、MCP 响应/权限、setup 脱敏、ToolAudit reason 脱敏。
- `SecretRedactorTest`：常见密钥模式、URL 去 query、普通文本不误伤。

## 边界

- 不引入 tenant/RLS/登录/OS sandbox。
- 密钥脱敏是模式匹配，不能识别所有自定义凭据；新增出口/日志时仍按“最小暴露”设计。
- 附件/导出仍受本地文件系统权限约束；D2e 只在用户上传脚本、自定义因子、Agent 可执行
  shell、不可信 MCP 等触发条件下评估隔离计算 Worker。
