package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.LlmUsage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话运行旁路日志 — 持久化一轮对话的流式增量/工具轨迹，用于崩溃恢复与审计。
 *
 * <p>主消息流（sess_*.json）只在轮次结束时落最终助手消息；如果进程在生成中崩溃，
 * 用户消息已落盘、助手消息丢失。本日志按 <b>run</b> 追加 NDJSON：
 * <pre>
 * {"t":"start","sessionId":...}
 * {"t":"delta","text":"..."}
 * {"t":"tool","tool":...}
 * {"t":"usage",...}
 * {"t":"end","status":"ok|recovered|closed"}
 * </pre>
 *
 * <p>没有 {@code end} 的日志 = 上次运行中断；会话加载时恢复为一条带「⚠️ 上次运行中断」
 * 标记的助手消息，并补写 {@code end:recovered}，避免重复恢复。已完成日志保留用于审计，
 * 按会话保留最近 50 个/7 天，启动新 run 时清理。
 */
final class ChatRunJournal {

    private static final Logger LOG = LoggerFactory.getLogger(ChatRunJournal.class);
    private static final int MAX_TEXT_CHARS = 20_000;
    private static final int MAX_FIELD_CHARS = 4_000;
    private static final int KEEP_RUNS = 50;
    private static final long KEEP_MS = 7L * 24 * 3600_000L;
    private static final Object RECOVER_LOCK = new Object();

    private final Path file;
    private final String runId;
    private FileChannel channel;
    private final Object writeLock = new Object();
    private int events;
    private volatile boolean finished;
    /** 最后一条完整行的文件末尾；跨 append 重试时用作截断边界。 */
    private long goodLength = -1L;

    private ChatRunJournal(Path file, String runId, FileChannel channel) {
        this.file = file;
        this.runId = runId;
        this.channel = channel;
    }

    String runId() { return runId; }
    Path file() { return file; }

    /** 恢复出的运行摘要。 */
    record Recovered(String runId, String startedAt, String text, List<String> tools) {}

    @FunctionalInterface
    interface RecoverySink {
        /** @return true = 恢复消息已持久化，可以补 journal 标记 */
        boolean persist(Recovered recovered);
    }

    /**
     * 开启一轮日志；目录不可写/参数非法时返回 null（对话继续，不因日志失败中断）。
     */
    static ChatRunJournal start(Path sessionsDir, String sessionId, String userId, String message) {
        if (sessionsDir == null || sessionId == null
            || !sessionId.matches("[A-Za-z0-9._-]{1,64}")) return null;
        try {
            Path dir = sessionsDir.resolve("runs").resolve(sessionId);
            Files.createDirectories(dir);
            prune(dir);
            String runId = "r-" + System.currentTimeMillis() + "-"
                + UUID.randomUUID().toString().substring(0, 8);
            Path file = dir.resolve(runId + ".jsonl");
            FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            var journal = new ChatRunJournal(file, runId, ch);
            journal.append(line(Map.of(
                "t", "start",
                "runId", runId,
                "sessionId", sessionId,
                "userId", userId == null ? "" : userId,
                "message", clip(message, MAX_FIELD_CHARS),
                "ts", Instant.now().toString())), true, false);
            return journal;
        } catch (Exception e) {
            LOG.warn("运行日志开启失败 {}（不影响对话）: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 记录流式增量并透传原 listener（null = 只记录，不向客户端推送）。 */
    ChatAgent.ChatListener wrap(ChatAgent.ChatListener delegate) {
        return new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) {
                tool(use);
                if (delegate != null) delegate.onToolUse(use);
            }
            @Override public void onDelta(String delta) {
                append(line(Map.of("t", "delta", "text", delta == null ? "" : delta)),
                    false, false);
                if (delegate != null) delegate.onDelta(delta);
            }
            @Override public void onUsage(LlmUsage usage) {
                usage(usage);
                if (delegate != null) delegate.onUsage(usage);
            }
        };
    }

    private void tool(AgentRunner.ToolUse use) {
        if (use == null) return;
        var m = new LinkedHashMap<String, Object>();
        m.put("t", "tool");
        m.put("tool", use.tool());
        m.put("args", clip(use.argsSummary(), MAX_FIELD_CHARS));
        m.put("result", clip(use.resultSummary(), MAX_FIELD_CHARS));
        m.put("status", use.status() != null ? use.status().name() : "");
        m.put("elapsedMs", use.elapsedMs());
        m.put("ts", Instant.now().toString());
        append(line(m), true, false);
    }

    private void usage(LlmUsage usage) {
        if (usage == null) return;
        append(line(Map.of(
            "t", "usage",
            "prompt", usage.promptTokens(),
            "cacheHit", usage.cacheHitTokens(),
            "completion", usage.completionTokens())), false, false);
    }

    /** 放弃收尾：不写 end，保留 journal 供下次恢复（用于最终回答未落盘）。 */
    void abandon(String reason) {
        synchronized (writeLock) {
            if (finished) return;
            finished = true;
            LOG.warn("运行日志未收尾 {}: {}", file, reason);
            try { channel.close(); } catch (IOException ignored) { }
        }
    }

    /** 正常收尾/异常收尾；幂等。end 写失败时自动重试一次。 */
    void finish(String status) {
        synchronized (writeLock) {
            if (finished) return;
            String end = line(Map.of("t", "end", "status",
                status == null || status.isBlank() ? "closed" : status,
                "ts", Instant.now().toString()));
            boolean written = append(end, true, true);
            if (!written) {
                // 第一次写失败（channel 已关/瞬时 IO）时自动重试一次；append 会按
                // goodLength 截掉半行，避免 end 拼在残行后面。
                try {
                    reopen();
                    written = append(end, true, true);
                } catch (Exception e) {
                    LOG.warn("运行日志 end 重试失败 {}: {}", file, e.getMessage());
                }
            }
            try { channel.close(); } catch (IOException ignored) { }
            if (written) finished = true;
        }
    }

    /** @return true = 本行成功落盘；false = 写失败（调用方保留重试机会） */
    private boolean append(String line, boolean force, boolean isEnd) {
        synchronized (writeLock) {
            // finished 必须在锁内判断：否则 delta 可能在 finish 关闭 channel 后才拿到锁，
            // 把 channel 重新打开并在 end 之后追加内容。收尾行由调用方显式标记，
            // 不再嗅探正文里的 "end" 子串。
            if (finished && !isEnd) return false;
            // 停止请求可能正在收尾：中断位会让 FileChannel 立即失败并关闭 channel，
            // 导致 end 写不进去、下次加载重复恢复。写日志期间暂时清位，写完恢复。
            boolean interrupted = Thread.interrupted();
            long before = -1L;
            try {
                before = goodLength >= 0 ? goodLength : channel.size();
                // 上一次失败可能留下半行：先回到最后一条完整行再写，保证重试幂等。
                if (channel.size() > before) channel.truncate(before);
                write(line, force);
                goodLength = channel.size();
                return true;
            } catch (java.nio.channels.ClosedChannelException closed) {
                // 中断可能落在 write/force 中途，channel 已永久关闭；重开并截断
                // 本次可能已写入的字节，保证重试幂等（不会整行重复）。
                boolean interruptedDuringWrite = Thread.interrupted();
                try {
                    reopen();
                    if (before >= 0) channel.truncate(before);
                    write(line, force);
                    goodLength = channel.size();
                    return true;
                } catch (Exception e) {
                    LOG.warn("运行日志写入失败 {}: {}", file, e.getMessage());
                    return false;
                } finally {
                    if (interruptedDuringWrite) Thread.currentThread().interrupt();
                }
            } catch (Exception e) {
                try {
                    if (before >= 0) channel.truncate(before);
                } catch (Exception ignored) { }
                LOG.warn("运行日志写入失败 {}: {}", file, e.getMessage());
                return false;
            } finally {
                if (interrupted || Thread.interrupted()) Thread.currentThread().interrupt();
            }
        }
    }

    private void write(String line, boolean force) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8));
        while (buf.hasRemaining()) channel.write(buf);
        int next = events + 1;
        if (force || next % 8 == 0) channel.force(false);
        events = next;
    }

    private void reopen() throws IOException {
        try { channel.close(); } catch (IOException ignored) { }
        channel = FileChannel.open(file, StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    private static String line(Map<String, Object> map) {
        return JsonUtils.toJson(map) + "\n";
    }

    /** 删除一个会话的全部运行日志（清空/删除会话时调用）。 */
    static void clear(Path sessionsDir, String sessionId) {
        if (sessionsDir == null || sessionId == null) return;
        Path dir = sessionsDir.resolve("runs").resolve(sessionId);
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) {
            // 目录不存在/权限不足：journal 只是旁路，不阻断会话删除
        }
    }

    /**
     * 恢复一个会话中所有未收尾的运行；每个 run 补写 end:recovered。
     * 调用方需保证会话当前没有活跃 run（运行中不扫描）。
     */
    static List<Recovered> recover(Path sessionsDir, String sessionId) {
        return recover(sessionsDir, sessionId, null);
    }

    /**
     * 先让调用方持久化恢复消息，成功后再截断/补 end:recovered；避免标记先写、
     * 消息后落盘失败导致部分回答永久丢失。
     */
    static List<Recovered> recover(Path sessionsDir, String sessionId, RecoverySink sink) {
        if (sessionsDir == null || sessionId == null) return List.of();
        Path dir = sessionsDir.resolve("runs").resolve(sessionId);
        if (!Files.isDirectory(dir)) return List.of();
        synchronized (RECOVER_LOCK) {
            var out = new ArrayList<Recovered>();
            List<Path> files;
            try (var stream = Files.list(dir)) {
                files = stream.filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                    .sorted().toList();
            } catch (Exception e) {
                return List.of();
            }
            for (Path file : files) {
                var recovered = recoverOne(file, sink);
                if (recovered != null) out.add(recovered);
            }
            return List.copyOf(out);
        }
    }

    private static Recovered recoverOne(Path file, RecoverySink sink) {
        String startedAt = "";
        StringBuilder text = new StringBuilder();
        var tools = new ArrayList<String>();
        boolean ended = false;
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (Exception e) {
            LOG.debug("运行日志恢复失败 {}: {}", file, e.getMessage());
            return null;
        }
        // 按字节跟踪最后一条完整行：崩溃可能留下半行/坏 UTF-8，直接把
        // end:recovered 追加在尾部会让下次恢复再次在坏行处 break、反复追加。
        long goodLength = 0L;
        int start = 0;
        for (int i = 0; i <= raw.length; i++) {
            if (i < raw.length && raw[i] != '\n') continue;
            int len = i - start;
            long lineEnd = i < raw.length ? (long) i + 1 : (long) i;
            if (len > 0) {
                String line = new String(raw, start, len, StandardCharsets.UTF_8);
                if (!line.isBlank()) {
                    Map<String, Object> m;
                    try {
                        var o = JsonUtils.parseObject(line);
                        if (o == null) break;
                        m = o.toMap();
                    } catch (Exception brokenTail) {
                        break;   // 崩溃写到的半行：其后不可信
                    }
                    String t = str(m.get("t"));
                    if ("start".equals(t)) {
                        startedAt = str(m.get("ts"));
                    } else if ("delta".equals(t)) {
                        if (text.length() < MAX_TEXT_CHARS) {
                            text.append(str(m.get("text")));
                        }
                    } else if ("tool".equals(t)) {
                        if (tools.size() < 30) {
                            tools.add(str(m.get("tool")) + " → " + str(m.get("result")));
                        }
                    } else if ("end".equals(t)) {
                        ended = true;
                    }
                }
            }
            goodLength = lineEnd;
            start = i + 1;
        }
        if (ended) return null;

        String runId = file.getFileName().toString().replace(".jsonl", "");
        String body = text.toString().strip();
        if (body.isEmpty() && tools.isEmpty()) {
            body = "（没有生成正文或工具轨迹）";
        }
        if (body.length() > MAX_TEXT_CHARS) body = body.substring(0, MAX_TEXT_CHARS) + "…";
        var recovered = new Recovered(runId, startedAt, body, List.copyOf(tools));
        if (sink != null && !sink.persist(recovered)) {
            return null;   // 消息没落盘：不截断、不写标记，下次继续尝试
        }
        try {
            if (goodLength < raw.length) {
                try (var ch = java.nio.channels.FileChannel.open(
                        file, StandardOpenOption.WRITE)) {
                    ch.truncate(goodLength);
                }
            }
            String marker = line(Map.of("t", "end", "status", "recovered",
                "ts", Instant.now().toString()));
            if (goodLength > 0 && raw[(int) goodLength - 1] != '\n') marker = "\n" + marker;
            Files.writeString(file, marker, StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        } catch (Exception e) {
            // D12：sink 已把消息落盘；标记失败时保留原 journal 审计并重命名为
            // .marker-failed（不再被 .jsonl 扫描，避免重复恢复），不再直接删除审计。
            LOG.warn("运行日志恢复标记失败 {}: {}", file, e.getMessage());
            try {
                Files.move(file, file.resolveSibling(file.getFileName() + ".marker-failed"));
            } catch (Exception moveFailed) {
                LOG.warn("运行日志恢复标记失败后归档失败 {}: {}",
                    file, moveFailed.getMessage());
            }
            return null;
        }
        return recovered;
    }

    private static void prune(Path dir) {
        try (var stream = Files.list(dir)) {
            var files = stream.filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                .sorted(Comparator.comparingLong(ChatRunJournal::mtime).reversed())
                .toList();
            long now = System.currentTimeMillis();
            for (int i = 0; i < files.size(); i++) {
                Path p = files.get(i);
                if (i >= KEEP_RUNS || now - mtime(p) > KEEP_MS) {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
    }

    private static long mtime(Path p) {
        try { return Files.getLastModifiedTime(p).toMillis(); } catch (Exception e) { return 0L; }
    }

    private static String str(Object v) { return v == null ? "" : String.valueOf(v); }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
