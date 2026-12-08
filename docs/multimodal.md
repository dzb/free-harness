# 多模态输入

对话输入支持**图片 + 语音转文字 + 文档**，目标是让手机截图/拍照、口述问题、PDF
报告都能直接进入同一条对话。

> 当前范围：图片 + 浏览器语音识别 + 现有文档抽取。
> 音频文件上传/服务端 ASR、视频、OCR、EXIF 方向校正不在本版。

## 图片

### 上传入口

- Web：📎 文件选择、📷 拍照（`capture=environment`，手机直接开相机）、粘贴截图、
  拖拽图片；
- TUI：附件路径上传（复用 `/api/chat/attachment`）；
- 单次最多 **3 张图片**（`ChatAttachments.MAX_IMAGES`）；单文件 base64 <= 6M
  （约 4.5MB 二进制）；待发区有缩略图，可逐张移除。

### 规范化（上传时）

`ImageInput` 在 `ChatAttachments.save` 里执行：

| 项 | 规则 |
|---|---|
| 像素保护 | 解码前检查宽×高；> 4000 万像素直接 400 |
| 最长边 | >1600 缩放（双线性） |
| 格式 | JPEG/PNG 且足够小 → 保留；GIF/WebP/超大图 → JPEG（不透明）或 PNG（alpha） |
| alpha | 透明图保留 PNG，其余转 JPEG（质量 0.85） |
| 文件名 | 格式变化时同步扩展名（如 `截图.webp` → `截图.jpg`） |
| 解码失败 | 保留原始字节，交给模型/去图降级处理 |

这样做的原因：不同 OpenAI 兼容网关对 WebP/GIF/超大截图的容忍度不同；统一成
JPEG/PNG + 1600 长边能显著减少「模型不支持视觉」类 400，也降低图片 token。

### 消费

- 普通对话：`ChatAgent` 把图片转 `image_url` content parts（OpenAI 兼容形状）；
- 对话诊股（PM loop）：同样带图，preamble 明确要求先读图、再与工具数据交叉印证；
- 深度诊断 DAG：暂不消费图片（显式日志提示用对话诊股）；
- 文本模型/网关拒绝含图请求：去掉图片重试一次，并提示用户转述图片内容（代码层
  确定性兜底，不依赖 prompt）。

图片内容不写入会话历史，只随当前轮注入；会话窗口内最近附件会继续带 3 轮
（`RECENT_ATTACHMENT_WINDOW`）。

## 语音

- Web 输入框的 🎤 使用浏览器 **Web Speech API**（`SpeechRecognition` /
  `webkitSpeechRecognition`），语言 `zh-CN`；
- 识别结果直接写入输入框，用户确认后按普通文本发送；
- 不录音上传、不落盘、不经过服务端 ASR；浏览器不支持时按钮禁用并提示；
- 语音识别由浏览器/系统服务完成，离线或无语音服务的环境可能不可用。

这是**语音转文字输入**，不是音频文件转写；音频文件上传/服务端 ASR 留后续。

## 文档

PDF/Word/文本等仍走 `ChatAttachments.extractText` 注入文本；文档同时进入
RAG 片段索引（见 [rag.md](rag.md)）。图片不参与文档抽取/RAG。

## API

```http
POST /api/chat/attachment
{"userId":"local","name":"截图.webp","mime":"image/webp","base64":"..."}
```

返回规范化后的 `attachmentId/name/kind/mime/size`；调用方应使用返回的 `name/mime`
展示（扩展名可能已变）。发送时通过 `attachmentIds` 带上。

## 边界与风险

- **浏览器语音识别**依赖 Chrome/Android WebView 等支持；iOS Safari/部分内嵌浏览器
  可能不可用。
- **不处理 EXIF**：手机竖拍照片若带方向元数据，ImageIO 不会自动旋转；本版不做。
- **GIF 只取首帧**；动图会丢动画。
- **无 OCR**：扫描件/纯图片里的文字不会被抽取为可检索文本；可走视觉模型读图，
  但不进 RAG。
- **图片不上历史**：刷新后只能看到文字回答；最近 3 轮窗口内可继续追问图片。
- **深度诊断 DAG 不看图**：看截图请用对话诊股/普通对话。

## 测试

- `ImageInputTest`：小图保留、超大不透明图缩放转 JPEG、透明图保留 PNG、GIF 转换、
  损坏图保留、扩展名替换。
- `ChatAttachmentsTest`：上传图片规范化后落盘/重新加载 mime 正确。
- `ChatPanel.spec.ts`：相机/语音入口渲染；语音识别结果写入输入框。
