# 文档 RAG 管线

把「上传的分析报告 / 抓取的网页原文」从**一次性 prompt 注入**升级为可检索的知识资产：
抽取 → 分块 → 落库 → 片段检索 → 来源引用。

> 检索是**词法 FTS**（FTS5 + CJK LIKE 兜底），不依赖 embedding。这是与
> `docs/memory-design.md` 相同的取舍：本地规模下 FTS 能拿大部分收益，向量检索留后续。
> 片段表结构不绑定具体检索方式，后续可加 embedding 列/外部向量库。

```mermaid
flowchart LR
  A[web_fetch 网页] --> C[DocumentKnowledgeIndex 网页全文归档]
  B[chat 上传文档] --> D[ChatAttachments 抽取]
  C --> E[DocumentChunkStore 分块]
  D --> E
  E --> F[(knowledge_documents<br/>knowledge_chunks + FTS)]
  F --> G[search_documents 片段检索]
  G --> H[Agent 回答 + 来源/片段引用]
  F --> I[/api/documents 搜索/列表/入库/删除]
```

## 分块

`TextChunker`：

| 参数 | 默认 | 说明 |
|---|---|---|
| 块上限 | 900 字符 | 段落优先；单段超长才按句末/窗口降级 |
| 重叠 | 120 字符 | 相邻块保留尾部上下文；放不下时宁丢重叠不超上限 |
| 单文档块数 | 200 | 超长文档截断，防单文档撑爆索引 |

- 空行分段；超长段落优先在 `。！？!?;；\n` 收口，避免把结论切成半句；
- 纯函数，无 LLM 依赖；CJK/英文共用字符上限（字符不是 token）。

## 存储

主库 `market.db`（app 级、可再生）：

| 表 | 用途 |
|---|---|
| `knowledge_documents` | 文档元数据：doc_id/source/title/url/owner/session/content_hash/chunk_count/updated_at |
| `knowledge_chunks` | 片段：chunk_id/doc_id/index/title/content |
| `knowledge_chunks_fts` | FTS5（unicode61），chunk_id UNINDEXED + title + content |

- `doc_id`：网页 `web-{urlHash}`、附件 `att-{owner+attachmentId hash}`、笔记 `note-{hash|uuid}`；
- 同 `doc_id` + 同内容 hash → 跳过（重复轮次不重复切块）；
- 内容变化 → 先删旧片段/FTS 再重建；
- 内容上限 200k 字符，超过截断；
- 索引写入 fail-soft：失败不影响 fetch/对话本身。

## 来源与隔离

| 来源 | source | owner | 可见性 |
|---|---|---|---|
| `web_fetch` 抓取网页 | `web` | `""` | 全局共享 |
| chat 上传文档 | `attachment` | userId | 仅本人 |
| API 文本入库 | `note` | userId | 仅本人 |

检索条件 = `owner='' OR owner=当前用户`；**A 用户上传的附件不会出现在 B 用户的检索结果里**。
网页片段全局共享（与现有 web 知识层语义一致）。

## 集成点

### 1. web_fetch

`DocumentKnowledgeIndex.index` 在 `documents` 表落网页全文归档后调用
`DocumentChunkStore.indexWeb`；网页全文仍可在 `documents` 表按 URL 刷新。
`documents_fts` 已删除，`documents` 不是检索面——所有搜索/列表/API 统一走
`knowledge_chunks` + `knowledge_chunks_fts`（唯一 FTS 真源）。

### 2. chat 附件

`ChatAgent.handleGeneralChat` 对文档类附件抽取文本后调用
`indexAttachment(userId, sessionId, attachmentId, name, text)`：

- 同轮仍把原文注入 prompt（附件内容不落会话历史）；
- 同时进入片段索引，后续可跨轮/跨会话检索；
- 图片不索引；不支持抽取的占位文本不入库。

### 3. Agent 工具

`search_documents`（web-research 能力，只读）改为**片段检索**：

- 返回来源类型（网页/附件/笔记）、标题、URL、片段号/总数、上下文 snippet；
- 网页超过 30 天标 `⏳旧`；
- 每次最多 8 条片段；引用时要求标来源/片段号。

### 4. HTTP API

```http
GET /api/documents?userId=local&limit=30
```

列表（全局网页 + 当前用户）+ `stats`。

```http
GET /api/documents/search?q=减持新规&userId=local&limit=8
```

`hits[]`：chunkId/docId/source/title/url/chunkIndex/chunks/snippet/ageDays。

```http
POST /api/documents
{"userId":"local","title":"减持笔记","url":"","content":"..."}
```

`201 {docId, chunks}`；空内容 400；传已有 `docId` 可更新（owner 必须一致）。

```http
DELETE /api/documents?docId=...&userId=local
```

只能删自己的文档；网页全局片段不能从用户端点删除。

## 边界与风险

- **不是语义检索**：同义词/改写查询可能漏；CJK 靠 FTS + LIKE 子串兜底。
- **不 OCR**：扫描 PDF/图片无文本层不索引；图片只走多模态注入，不进知识库。
- **附件索引时机**：在首次进入 general chat 抽取时索引，不是上传瞬间；只上传不发送
  不会产生片段。
- **不自动召回**：模型需调用 `search_documents`；没有每轮自动注入 top-k（避免上下文
  膨胀和无关片段污染）。
- **长文档截断**：200k 字符 / 200 块上限；超出部分不索引。
- **时效**：网页片段按 `updated_at` 标旧；附件没有时效语义。
- **重复内容**：同 doc_id 同 hash 跳过；换标题/URL 但内容相同不会重建。

## 测试

- `TextChunkerTest`：空文本、短段落合并、超长段句末切分/重叠、块数上限、不可变返回。
- `DocumentChunkStoreTest`：CJK 片段检索、owner 隔离、网页全局可见、同内容去重、
  更新后重建、列表/统计/删除、超长截断、FTS 语法注入兜底。
- `DocumentKnowledgeIndexTest`：网页全文落库同时产出可检索片段。
- `AgentAppSmokeTest`：`/api/documents` 入库 → 搜索 → 列表 → 删除。
