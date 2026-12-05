package com.jujin.harness.infra.mcp;

import com.jujin.harness.infra.web.SsrfGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 绑定 loopback 的固定目标代理 — 给 MCP SDK 的 HttpClient 用。
 *
 * <p>MCP SDK 只接受 URL 并自行创建 HttpClient；无法直接注入固定 IP。这里在
 * 本机起一个极小的 forward proxy，SDK 的 CONNECT/HTTP 请求都先到 loopback 代理，
 * 代理只连接启动时校验过的 {@code SsrfGuard.Target.address()}，不会再做 DNS。
 * HTTPS 的 CONNECT 是纯字节隧道，SNI/证书仍由客户端按原 host 校验。
 *
 * <p>只服务当前 MCP transport，不能当通用代理；随 client 关闭。
 */
final class PinnedProxy implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PinnedProxy.class);
    private static final int CONNECT_TIMEOUT_MS = 10_000;

    private final ServerSocket server;
    private final InetAddress targetAddress;
    private final int targetPort;
    private final String targetHost;
    private final boolean targetTls;
    private final Thread acceptor;
    private volatile boolean closed;

    private PinnedProxy(ServerSocket server, SsrfGuard.Target target) {
        URI uri = target.uri();
        this.server = server;
        this.targetAddress = target.address();
        this.targetTls = "https".equalsIgnoreCase(uri.getScheme());
        this.targetPort = uri.getPort() > 0 ? uri.getPort() : (targetTls ? 443 : 80);
        this.targetHost = target.host();
        this.acceptor = Thread.ofVirtual().name("mcp-pinned-proxy").start(this::acceptLoop);
    }

    static PinnedProxy start(SsrfGuard.Target target) throws IOException {
        var socket = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        return new PinnedProxy(socket, target);
    }

    int port() {
        return server.getLocalPort();
    }

    ProxySelector selector() {
        return ProxySelector.of(new InetSocketAddress("127.0.0.1", port()));
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = server.accept();
                Thread.ofVirtual().name("mcp-proxy-conn").start(() -> handle(client));
            } catch (IOException e) {
                if (!closed) LOG.warn("MCP pinned proxy accept failed: {}", e.getMessage());
            }
        }
    }

    private void handle(Socket client) {
        try (client; var in = new BufferedInputStream(client.getInputStream())) {
            OutputStream out = client.getOutputStream();
            String requestLine = readLine(in, 16_384);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ", 3);
            if (parts.length < 2) return;
            var headers = readHeaders(in);
            if ("CONNECT".equalsIgnoreCase(parts[0])) {
                handleConnect(client, in, out, headers);
            } else {
                handleHttp(parts[0], parts[1], parts.length > 2 ? parts[2] : "HTTP/1.1",
                    in, out, headers);
            }
        } catch (IOException e) {
            LOG.debug("MCP pinned proxy connection closed: {}", e.getMessage());
        }
    }

    private void handleConnect(Socket client, InputStream clientIn, OutputStream clientOut,
                               List<String> headers) throws IOException {
        Socket target = connectTarget();
        try (target) {
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n"
                .getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();
            Thread upload = Thread.ofVirtual().start(() -> copy(clientIn, target));
            copy(target, clientOut);
            try { upload.join(); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void handleHttp(String method, String requestTarget, String version,
                            InputStream clientIn, OutputStream clientOut,
                            List<String> headers) throws IOException {
        if (targetTls) {
            throw new IOException("HTTPS 请求必须走 CONNECT，拒绝明文转发");
        }
        URI absolute = null;
        if (requestTarget.startsWith("http://") || requestTarget.startsWith("https://")) {
            try { absolute = URI.create(requestTarget); } catch (RuntimeException ignored) { }
        }
        String path = absolute != null
            ? (absolute.getRawPath() == null || absolute.getRawPath().isEmpty()
                ? "/" : absolute.getRawPath())
                + (absolute.getRawQuery() != null ? "?" + absolute.getRawQuery() : "")
            : requestTarget;
        long contentLength = contentLength(headers);
        boolean chunked = hasChunked(headers);

        try (Socket target = connectTarget()) {
            OutputStream targetOut = target.getOutputStream();
            var request = new StringBuilder()
                .append(method).append(' ').append(path).append(' ').append(version).append("\r\n");
            boolean hostSeen = false;
            for (String h : headers) {
                String lower = h.toLowerCase(Locale.ROOT);
                if (lower.startsWith("proxy-connection:") || lower.startsWith("connection:")) {
                    continue;
                }
                if (lower.startsWith("host:")) hostSeen = true;
                request.append(h).append("\r\n");
            }
            if (!hostSeen) request.append("Host: ").append(hostHeader()).append("\r\n");
            // 代理不复用连接；SSE 的响应流仍会持续到服务端关闭/客户端断开。
            request.append("Connection: close\r\n\r\n");
            targetOut.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            targetOut.flush();
            if (contentLength > 0) copyN(clientIn, targetOut, contentLength);
            else if (chunked) copyChunked(clientIn, targetOut);
            targetOut.flush();
            copy(target, clientOut);
        }
    }

    private Socket connectTarget() throws IOException {
        Socket target = new Socket();
        target.connect(new InetSocketAddress(targetAddress, targetPort), CONNECT_TIMEOUT_MS);
        target.setSoTimeout(0);
        return target;
    }

    private String hostHeader() {
        return targetHost + (targetPort == (targetTls ? 443 : 80) ? "" : ":" + targetPort);
    }

    private static long contentLength(List<String> headers) {
        for (String h : headers) {
            int colon = h.indexOf(':');
            if (colon > 0 && "content-length".equalsIgnoreCase(h.substring(0, colon).strip())) {
                try { return Long.parseLong(h.substring(colon + 1).strip()); }
                catch (NumberFormatException ignored) { return 0; }
            }
        }
        return 0;
    }

    private static boolean hasChunked(List<String> headers) {
        for (String h : headers) {
            int colon = h.indexOf(':');
            if (colon > 0 && "transfer-encoding".equalsIgnoreCase(h.substring(0, colon).strip())
                && h.substring(colon + 1).toLowerCase(Locale.ROOT).contains("chunked")) return true;
        }
        return false;
    }

    private static void copyN(InputStream in, OutputStream out, long n) throws IOException {
        byte[] buf = new byte[8192];
        long left = n;
        while (left > 0) {
            int read = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (read < 0) throw new IOException("request body truncated");
            out.write(buf, 0, read);
            left -= read;
        }
    }

    /** 原样转发 chunked 请求体（保留 chunk framing，服务端可继续解析）。 */
    private static void copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String line = readLine(in, 8192);
            if (line == null) throw new IOException("chunked request truncated");
            out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            int semi = line.indexOf(';');
            int size;
            try { size = Integer.parseInt((semi >= 0 ? line.substring(0, semi) : line).strip(), 16); }
            catch (NumberFormatException e) { throw new IOException("invalid chunk size"); }
            if (size == 0) {
                // trailers
                while (true) {
                    String trailer = readLine(in, 16_384);
                    if (trailer == null || trailer.isEmpty()) break;
                    out.write((trailer + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                }
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
            copyN(in, out, size);
            String crlf = readLine(in, 8);
            if (crlf == null || !crlf.isEmpty()) throw new IOException("bad chunk terminator");
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    private static void copy(Socket from, OutputStream to) {
        try (InputStream in = from.getInputStream()) {
            in.transferTo(to);
            to.flush();
        } catch (IOException ignored) {
            // 对端关闭是正常生命周期
        }
    }

    private static void copy(InputStream in, Socket to) {
        try (OutputStream out = to.getOutputStream()) {
            in.transferTo(out);
            out.flush();
        } catch (IOException ignored) {
            // 对端关闭是正常生命周期
        }
    }

    private static List<String> readHeaders(InputStream in) throws IOException {
        var headers = new ArrayList<String>();
        for (int i = 0; i < 200; i++) {
            String line = readLine(in, 16_384);
            if (line == null || line.isEmpty()) break;
            headers.add(line);
        }
        return headers;
    }

    private static String readLine(InputStream in, int max) throws IOException {
        var out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                byte[] bytes = out.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') len--;
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (out.size() >= max) throw new IOException("header line too long");
            out.write(b);
        }
        if (out.size() == 0) return null;
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        acceptor.interrupt();
    }
}
