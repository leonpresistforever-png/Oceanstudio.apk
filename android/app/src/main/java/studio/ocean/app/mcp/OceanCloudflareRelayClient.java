package studio.ocean.app.mcp;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONObject;

/**
 * Zero-dependency RFC 6455 TLS WebSocket client with auto-reconnect and bounded RPC execution
 * for connecting OceanMcpHostService to the Ocean Studio Cloudflare Worker MCP Relay.
 */
final class OceanCloudflareRelayClient {
    interface Handler {
        void onConnected(String publicMcpUrl);
        void onDisconnected(String reason);
        JSONObject onRpcRequest(String method, String body);
        void onLog(String message);
    }

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 90_000;
    private static final int PING_INTERVAL_MS = 25_000;
    private static final long MAX_BACKOFF_MS = 15_000;

    private final URI relayBaseUri;
    private final String sessionId;
    private final String bearerToken;
    private final Handler handler;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();
    private final ExecutorService rpcPool = Executors.newFixedThreadPool(8);
    private volatile Socket socket;
    private volatile OutputStream out;
    private Thread thread;

    OceanCloudflareRelayClient(String relayBaseUrl, String sessionId, String bearerToken, Handler handler) {
        String clean = relayBaseUrl == null ? "" : relayBaseUrl.trim();
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        URI parsed;
        try {
            parsed = clean.isEmpty() ? null : URI.create(clean);
        } catch (Throwable ignored) {
            parsed = null;
        }
        this.relayBaseUri = parsed;
        this.sessionId = sessionId;
        this.bearerToken = bearerToken;
        this.handler = handler;
    }

    boolean isConnected() {
        return connected.get();
    }

    String getPublicMcpUrl() {
        if (relayBaseUri == null) return "";
        return relayBaseUri.toString() + "/mcp/" + sessionId;
    }

    String getRevokeUrl() {
        if (relayBaseUri == null) return "";
        return relayBaseUri.toString() + "/api/sessions/" + sessionId + "/revoke";
    }

    void start() {
        thread = new Thread(this::runWithReconnect, "ocean-cf-relay-ws");
        thread.start();
    }

    void close() {
        closed.set(true);
        connected.set(false);
        Socket s = socket;
        if (s != null) {
            try { sendFrame(0x8, new byte[0]); } catch (Throwable ignored) {}
            try { s.close(); } catch (Throwable ignored) {}
            socket = null;
        }
        out = null;
        if (thread != null) {
            thread.interrupt();
        }
        rpcPool.shutdownNow();
    }

    private void runWithReconnect() {
        if (relayBaseUri == null || relayBaseUri.getHost() == null || relayBaseUri.getHost().isEmpty()) {
            handler.onDisconnected("Invalid Cloudflare Relay URL");
            return;
        }
        long backoffMs = 1_000;
        while (!closed.get()) {
            boolean authRejected = connectOnce();
            connected.set(false);
            if (closed.get() || authRejected) break;
            handler.onDisconnected("Relay disconnected — reconnecting in " + (backoffMs / 1000) + "s...");
            handler.onLog("Reconnecting to Cloudflare MCP Relay in " + (backoffMs / 1000) + "s...");
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                if (closed.get()) break;
            }
            backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
        }
    }

    /** Returns true if connection failed due to HTTP 401/403 auth rejection (do not retry). */
    private boolean connectOnce() {
        Thread pingThread = null;
        Socket s = null;
        try {
            String scheme = relayBaseUri.getScheme() == null ? "https" : relayBaseUri.getScheme().toLowerCase(Locale.ROOT);
            boolean tls = !"http".equals(scheme) && !"ws".equals(scheme);
            String host = relayBaseUri.getHost();
            int port = relayBaseUri.getPort() > 0 ? relayBaseUri.getPort() : (tls ? 443 : 80);
            String basePath = relayBaseUri.getPath() == null ? "" : relayBaseUri.getPath();
            String wsPath = basePath + "/ws/" + sessionId;

            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            raw.setSoTimeout(READ_TIMEOUT_MS);
            if (tls) {
                SSLSocketFactory sf = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) sf.createSocket(raw, host, port, true);
                ssl.setSoTimeout(READ_TIMEOUT_MS);
                ssl.startHandshake();
                s = ssl;
            } else {
                s = raw;
            }
            socket = s;
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream os = s.getOutputStream();
            out = os;

            byte[] keyBytes = new byte[16];
            rng.nextBytes(keyBytes);
            String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String hostHeader = (port == (tls ? 443 : 80)) ? host : host + ":" + port;
            String req = "GET " + wsPath + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Authorization: Bearer " + bearerToken + "\r\n\r\n";
            os.write(req.getBytes(StandardCharsets.UTF_8));
            os.flush();

            String statusHeaders = readHttpHeaders(in);
            if (!statusHeaders.startsWith("HTTP/1.1 101") && !statusHeaders.startsWith("HTTP/1.0 101")) {
                String firstLine = statusHeaders.isEmpty() ? "empty response" : statusHeaders.split("\r\n", 2)[0];
                handler.onDisconnected("Relay handshake rejected: " + firstLine);
                handler.onLog("Relay handshake rejected: " + firstLine);
                return firstLine.contains(" 401") || firstLine.contains(" 403");
            }

            connected.set(true);
            handler.onConnected(getPublicMcpUrl());
            handler.onLog("Connected to Cloudflare MCP Relay: " + getPublicMcpUrl());

            final Socket activeSocket = s;
            pingThread = new Thread(() -> keepAliveLoop(activeSocket), "ocean-cf-relay-ping");
            pingThread.setDaemon(true);
            pingThread.start();

            ByteArrayOutputStream fragBuf = new ByteArrayOutputStream();
            while (!closed.get()) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((readByte(in) & 0xFF) << 8) | (readByte(in) & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (readByte(in) & 0xFF);
                }
                if (len < 0 || len > 32L * 1024L * 1024L) {
                    throw new IOException("WebSocket frame too large: " + len);
                }
                byte[] maskKey = new byte[4];
                if (masked) readFully(in, maskKey);
                byte[] payload = new byte[(int) len];
                readFully(in, payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i & 3];
                }

                if (opcode == 0x8) { // close
                    break;
                } else if (opcode == 0x9) { // ping
                    sendFrame(0xA, payload);
                } else if (opcode == 0xA) { // pong
                    // keepalive ack
                } else if (opcode == 0x1 || opcode == 0x2 || opcode == 0x0) {
                    fragBuf.write(payload);
                    if (fin) {
                        String text = fragBuf.toString("UTF-8");
                        fragBuf.reset();
                        handleMessage(text);
                    }
                }
            }
        } catch (Throwable t) {
            if (!closed.get()) handler.onLog("Relay error: " + t.getMessage());
        } finally {
            connected.set(false);
            if (pingThread != null) pingThread.interrupt();
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
            if (socket == s) {
                socket = null;
                out = null;
            }
        }
        return false;
    }

    private void keepAliveLoop(Socket activeSocket) {
        while (!closed.get() && socket == activeSocket && !activeSocket.isClosed()) {
            try {
                Thread.sleep(PING_INTERVAL_MS);
                if (closed.get() || socket != activeSocket) break;
                sendText("{\"type\":\"ping\"}");
            } catch (Throwable ignored) {
                break;
            }
        }
    }

    private void handleMessage(String text) {
        if ("pong".equals(text)) return;
        final JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (Throwable ignored) {
            return;
        }
        String type = msg.optString("type");
        if (!"rpc".equals(type)) return;
        String rpcId = msg.optString("rpcId");
        String method = msg.optString("method", "POST");
        String body = msg.optString("body", "");
        if (rpcPool.isShutdown()) return;
        rpcPool.execute(() -> {
            try {
                JSONObject res = handler.onRpcRequest(method, body);
                JSONObject reply = new JSONObject()
                        .put("type", "rpc_result")
                        .put("rpcId", rpcId)
                        .put("status", res.optInt("status", 200))
                        .put("body", res.optString("body", "{}"));
                sendText(reply.toString());
            } catch (Throwable t) {
                try {
                    JSONObject reply = new JSONObject()
                            .put("type", "rpc_result")
                            .put("rpcId", rpcId)
                            .put("status", 500)
                            .put("body", new JSONObject().put("error", String.valueOf(t.getMessage())).toString());
                    sendText(reply.toString());
                } catch (Throwable ignored) {}
            }
        });
    }

    private void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        OutputStream os = out;
        if (os == null) throw new IOException("WebSocket not open");
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write(0x80 | (opcode & 0x0F));
        if (payload.length < 126) {
            frame.write(0x80 | payload.length);
        } else if (payload.length <= 0xFFFF) {
            frame.write(0x80 | 126);
            frame.write((payload.length >> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            long l = payload.length;
            for (int i = 7; i >= 0; i--) frame.write((int) ((l >> (8 * i)) & 0xFF));
        }
        frame.write(mask);
        for (int i = 0; i < payload.length; i++) frame.write(payload[i] ^ mask[i & 3]);
        synchronized (writeLock) {
            os.write(frame.toByteArray());
            os.flush();
        }
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1, cur, state = 0;
        while ((cur = in.read()) != -1) {
            buf.write(cur);
            if (cur == '\n' && prev == '\r') {
                if (state == 1) break;
                state = 1;
            } else if (cur != '\r') {
                state = 0;
            }
            prev = cur;
            if (buf.size() > 16384) break;
        }
        return buf.toString("UTF-8");
    }

    private static int readByte(InputStream in) throws IOException {
        int v = in.read();
        if (v < 0) throw new IOException("Unexpected EOF");
        return v;
    }

    private static void readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) throw new IOException("Unexpected EOF");
            off += n;
        }
    }
}
