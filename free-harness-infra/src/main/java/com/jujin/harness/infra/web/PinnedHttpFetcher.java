package com.jujin.harness.infra.web;

import com.jujin.harness.market.DataUtils;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 固定 IP 的极小 HTTP/1.1 GET 客户端 — 仅给 web_fetch 本地直连用。
 *
 * <p>JDK HttpClient 只接受 URL，会在发送时重新做一次 DNS 解析；先
 * {@link SsrfGuard#resolvePublic} 再 HttpClient 仍存在 DNS rebinding TOCTOU：
 * 校验时返回公网 IP，连接时换成内网 IP。这里把解析出的 {@link java.net.InetAddress}
 * 直接交给 Socket，同时保留原始 Host/SNI，HTTPS 证书仍按原 host 校验。
 *
 * <p>不跟随重定向、不走系统代理；只支持 GET + Content-Length/chunked，
 * 响应体超过 maxBytes 直接失败（web_fetch 本来就有 5MB 上限）。
 */
final class PinnedHttpFetcher {

    private PinnedHttpFetcher() {}

    record Response(int status, Map<String, String> headers, byte[] body) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    static Response get(SsrfGuard.Target target, int timeoutMs, int maxBytes) throws IOException {
        URI uri = target.uri();
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        boolean https = "https".equals(scheme);
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        String host = target.host();
        String hostHeader = host + (uri.getPort() > 0 ? ":" + port : "");

        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(target.address(), port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            if (https) {
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(socket, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                // URI.getHost() 对 IPv6 返回 [::1] 形式；SNIHostName 只接受域名。
                if (!host.startsWith("[") && !isIpLiteral(host)) {
                    params.setServerNames(List.of(new SNIHostName(host)));
                }
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                socket = ssl;
            }
            OutputStream out = socket.getOutputStream();
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "User-Agent: " + DataUtils.UA + "\r\n"
                + "Accept: */*\r\n"
                + "Accept-Encoding: identity\r\n"
                + "Connection: close\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();

            InputStream in = socket.getInputStream();
            String statusLine = readLine(in, 8192);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                throw new IOException("invalid HTTP status line");
            }
            String[] statusParts = statusLine.split(" ", 3);
            int status;
            try {
                status = Integer.parseInt(statusParts[1]);
            } catch (Exception e) {
                throw new IOException("invalid HTTP status: " + statusLine);
            }
            var headers = new LinkedHashMap<String, String>();
            for (int i = 0; i < 200; i++) {
                String line = readLine(in, 16_384);
                if (line == null || line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.putIfAbsent(line.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).strip());
                }
            }
            byte[] body = readBody(in, headers, maxBytes);
            return new Response(status, Map.copyOf(headers), body);
        } finally {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private static boolean isIpLiteral(String host) {
        return host.matches("[0-9.]+") || host.contains(":");
    }

    private static byte[] readBody(InputStream in, Map<String, String> headers, int maxBytes)
            throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            return readChunked(in, maxBytes);
        }
        String cl = headers.get("content-length");
        if (cl != null) {
            long length;
            try {
                length = Long.parseLong(cl.strip());
            } catch (NumberFormatException e) {
                throw new IOException("invalid Content-Length: " + cl);
            }
            if (length > maxBytes) throw new IOException("响应超过 " + maxBytes + " 字节上限");
            return readExactly(in, (int) length);
        }
        return readUntilEof(in, maxBytes);
    }

    private static byte[] readChunked(InputStream in, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream();
        while (true) {
            String line = readLine(in, 8192);
            if (line == null) throw new EOFException("truncated chunked body");
            int semi = line.indexOf(';');
            String hex = (semi >= 0 ? line.substring(0, semi) : line).strip();
            int size;
            try {
                size = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("invalid chunk size: " + line);
            }
            if (size == 0) {
                // trailers
                while (true) {
                    String trailer = readLine(in, 16_384);
                    if (trailer == null || trailer.isEmpty()) break;
                }
                return out.toByteArray();
            }
            if (size > maxBytes - out.size()) {
                throw new IOException("响应超过 " + maxBytes + " 字节上限");
            }
            out.write(readExactly(in, size));
            String crlf = readLine(in, 8);
            if (crlf == null) throw new EOFException("truncated chunk terminator");
        }
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(out, off, length - off);
            if (n < 0) throw new EOFException("truncated body");
            off += n;
        }
        return out;
    }

    private static byte[] readUntilEof(InputStream in, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (n > maxBytes - out.size()) {
                throw new IOException("响应超过 " + maxBytes + " 字节上限");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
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
            if (out.size() >= max) throw new IOException("HTTP header line too long");
            out.write(b);
        }
        if (out.size() == 0) return null;
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }
}
