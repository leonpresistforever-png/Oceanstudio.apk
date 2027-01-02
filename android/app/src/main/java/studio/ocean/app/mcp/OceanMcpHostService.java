package studio.ocean.app.mcp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.util.Base64;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.OceanPaths;
import studio.ocean.app.library.OceanLibraryStore;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.auth.AuthSessionManager;
import studio.ocean.app.providers.auth.AuthTransaction;
import studio.ocean.app.providers.auth.SessionCookieFallback;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;
import studio.ocean.app.render.OceanViewportActivity;

/**
 * Foreground service hosting Ocean Terminal's Streamable HTTP MCP 2025-03-26 server
 * on 127.0.0.1:8787 with optional one-tap Cloudflare HTTPS Tunnel (cloudflared).
 */
public final class OceanMcpHostService extends Service {
    public static final String PROTOCOL_VERSION = "2025-03-26";
    public static final String DEFAULT_CLOUDFLARE_RELAY_URL = "https://ocean-mcp-relay.effectcraft-mcp.workers.dev";
    public static final int BUILTIN_TOOL_COUNT = 17;
    public static final int DEFAULT_PORT = 8787;
    public static final String ACTION_STOP = "studio.ocean.app.mcp.STOP_HOST";
    private static final String CHANNEL_ID = "ocean_mcp_host";
    private static final int NOTIF_ID = 787;
    private static final int MAX_OUTPUT_BYTES = 512 * 1024;
    private static final String[] SUPPORTED_PROTOCOLS = new String[]{"2025-06-18", "2025-03-26", "2024-11-05"};
    private static final Pattern TRY_CF_PATTERN = Pattern.compile("https://[a-z0-9-]+\\.trycloudflare\\.com", Pattern.CASE_INSENSITIVE);

    private static volatile OceanMcpHostService instance;
    private final LocalBinder binder = new LocalBinder();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<String> logs = Collections.synchronizedList(new ArrayList<>());
    private final java.util.concurrent.ConcurrentHashMap<String, String> csrfTokens = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, JSONObject> observedQuota = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile long modelsCacheAtMs;
    private volatile JSONObject modelsCache;

    private ServerSocket serverSocket;
    private Process tunnelProcess;
    private OceanCloudflareRelayClient relayClient;
    private volatile boolean running;
    private volatile boolean batchApproved = true;
    private volatile String approvalMode = "batch-approved";
    private volatile String bearerToken = "";
    private volatile String sessionId = "";
    private volatile String relayBaseUrl = "";
    private volatile String publicUrl = "";
    private volatile String tunnelStatus = "Stopped";
    private final java.util.concurrent.atomic.AtomicBoolean installingCloudflared = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile boolean cancelCloudflaredInstall;
    private volatile int installProgressPct;
    private volatile String installStage = "";
    private volatile int requestCount;
    private volatile int port = DEFAULT_PORT;

    public final class LocalBinder extends Binder {
        public OceanMcpHostService service() { return OceanMcpHostService.this; }
    }

    public static OceanMcpHostService getActive() { return instance; }

    public static void notifyToolsChanged() {
        OceanMcpHostService svc = instance;
        if (svc != null) {
            svc.modelsCacheAtMs = 0L;
            if (svc.running) {
                int count = ProviderTemplateRegistry.listConnectedTools(svc).size();
                svc.addLog("MCP tools refreshed (" + count + " connected provider tool" + (count == 1 ? "" : "s") + ")");
            }
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ensureChannel();
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopHost();
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        stopHost();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    public boolean isRunning() { return running; }
    public int getPort() { return port; }
    public String getLocalUrl() { return "http://127.0.0.1:" + port + "/mcp"; }
    public String getPublicUrl() { return publicUrl; }
    public String getRelayBaseUrl() { return relayBaseUrl; }
    public String getSessionId() { return sessionId; }
    public String getBearerToken() { return bearerToken; }
    public String getTunnelStatus() { return tunnelStatus; }
    public String getApprovalMode() { return approvalMode; }
    public boolean isBatchApproved() { return batchApproved; }
    public int getRequestCount() { return requestCount; }
    public boolean isInstallingCloudflared() { return installingCloudflared.get(); }
    public int getInstallProgressPct() { return installProgressPct; }
    public String getInstallStage() { return installStage; }
    public boolean isCloudflaredInstalled() { return CloudflaredInstaller.isInstalled(this); }
    public String getCloudflaredVersion() { return CloudflaredInstaller.getInstalledVersion(this); }
    public boolean isRelayConnected() { return relayClient != null && relayClient.isConnected(); }
    public int getTotalToolCount() { return BUILTIN_TOOL_COUNT + ProviderTemplateRegistry.listConnectedTools(this).size(); }
    public List<String> getRecentLogs() {
        synchronized (logs) { return new ArrayList<>(logs); }
    }

    public void setApprovalMode(String mode) {
        this.approvalMode = mode;
        this.batchApproved = !"per-command".equals(mode);
        addLog("Approval mode -> " + mode);
    }

    public synchronized void startHost(boolean startCloudflareTunnel, String namedTunnelToken, String mode) {
        startHost(startCloudflareTunnel, namedTunnelToken, startCloudflareTunnel ? DEFAULT_CLOUDFLARE_RELAY_URL : "", mode);
    }

    public synchronized void startHost(boolean startCloudflareTunnel, String namedTunnelToken, String cfRelayUrl, String mode) {
        setApprovalMode(mode == null ? "batch-approved" : mode);
        String cleanRelay = cfRelayUrl == null ? "" : cfRelayUrl.trim();
        if (running) {
            if (!cleanRelay.isEmpty() && relayClient == null) {
                launchRelay(cleanRelay);
            } else if (startCloudflareTunnel && tunnelProcess == null && cleanRelay.isEmpty()) {
                launchTunnel(namedTunnelToken);
            }
            return;
        }
        byte[] rawTok = new byte[24];
        new SecureRandom().nextBytes(rawTok);
        bearerToken = Base64.encodeToString(rawTok, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        byte[] rawSid = new byte[24];
        new SecureRandom().nextBytes(rawSid);
        sessionId = Base64.encodeToString(rawSid, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        relayBaseUrl = cleanRelay;
        publicUrl = cleanRelay.isEmpty() ? "" : (trimTrailingSlash(cleanRelay) + "/mcp/" + sessionId);
        requestCount = 0;
        running = true;
        cancelCloudflaredInstall = false;
        if (!cleanRelay.isEmpty()) {
            tunnelStatus = "Connecting to Cloudflare MCP Relay...";
        } else {
            tunnelStatus = startCloudflareTunnel ? "Starting Cloudflare HTTPS tunnel..." : "Local only (127.0.0.1:" + port + ")";
        }
        startForeground(NOTIF_ID, buildNotification("Listening on 127.0.0.1:" + port));
        ensureFlareAssets();
        pool.execute(this::acceptLoop);
        addLog("MCP server started on http://127.0.0.1:" + port + "/mcp (" + approvalMode + ")");
        if (!cleanRelay.isEmpty()) {
            launchRelay(cleanRelay);
        } else if (startCloudflareTunnel) {
            launchTunnel(namedTunnelToken);
        }
    }

    public synchronized void stopHost() {
        running = false;
        cancelCloudflaredInstall = true;
        OceanCloudflareRelayClient rc = relayClient;
        String revokeTok = bearerToken;
        relayClient = null;
        if (rc != null) {
            String revokeUrl = rc.getRevokeUrl();
            rc.close();
            if (!revokeTok.isEmpty() && !revokeUrl.isEmpty()) {
                pool.execute(() -> {
                    try {
                        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(revokeUrl).openConnection();
                        conn.setRequestMethod("POST");
                        conn.setRequestProperty("Authorization", "Bearer " + revokeTok);
                        conn.setConnectTimeout(5000);
                        conn.setReadTimeout(5000);
                        conn.getResponseCode();
                        conn.disconnect();
                    } catch (Throwable ignored) {}
                });
            }
        }
        bearerToken = "";
        sessionId = "";
        publicUrl = "";
        tunnelStatus = "Stopped";
        if (tunnelProcess != null) {
            tunnelProcess.destroy();
            tunnelProcess = null;
        }
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) {}
            serverSocket = null;
        }
        addLog("MCP server stopped & token revoked");
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
    }

    public String buildClientConfigJson() {
        try {
            String url = publicUrl.isEmpty() ? getLocalUrl() : publicUrl;
            JSONObject headers = new JSONObject().put("Authorization", "Bearer " + bearerToken);
            JSONObject ocean = new JSONObject()
                    .put("type", "streamable-http")
                    .put("url", url)
                    .put("headers", headers);
            JSONObject servers = new JSONObject().put("ocean", ocean);
            return new JSONObject().put("mcpServers", servers).toString(2);
        } catch (Throwable t) {
            return "{}";
        }
    }

    public String buildCurlSnippet() {
        String url = publicUrl.isEmpty() ? getLocalUrl() : publicUrl;
        return "curl -sS -X POST \"" + url + "\" "
                + "-H \"Content-Type: application/json\" "
                + "-H \"Authorization: Bearer " + bearerToken + "\" "
                + "-d '{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}'";
    }

    private static String trimTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }

    private void addLog(String msg) {
        synchronized (logs) {
            logs.add(0, msg);
            while (logs.size() > 40) logs.remove(logs.size() - 1);
        }
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"));
            while (running && !serverSocket.isClosed()) {
                Socket client = serverSocket.accept();
                pool.execute(() -> handleClient(client));
            }
        } catch (Throwable t) {
            if (running) addLog("Server error: " + t.getMessage());
        }
    }

    private void launchRelay(String relayUrl) {
        relayBaseUrl = relayUrl;
        OceanCloudflareRelayClient client = new OceanCloudflareRelayClient(
                relayUrl,
                sessionId,
                bearerToken,
                new OceanCloudflareRelayClient.Handler() {
                    @Override public void onConnected(String url) {
                        publicUrl = url;
                        tunnelStatus = "Live on Cloudflare MCP Relay";
                        updateNotification("Live: " + url);
                    }
                    @Override public void onDisconnected(String reason) {
                        if (running) {
                            tunnelStatus = reason;
                            addLog(reason);
                        }
                    }
                    @Override public JSONObject onRpcRequest(String method, String body) {
                        return handleRpcHttp(method, body);
                    }
                    @Override public void onLog(String message) {
                        addLog(message);
                    }
                });
        relayClient = client;
        client.start();
    }

    private JSONObject handleRpcHttp(String method, String text) {
        JSONObject out = new JSONObject();
        try {
            if ("GET".equalsIgnoreCase(method)) {
                JSONArray names = new JSONArray();
                JSONArray tools = buildTools();
                for (int i = 0; i < tools.length(); i++) names.put(tools.getJSONObject(i).getString("name"));
                return out.put("status", 200).put("body", new JSONObject().put("ok", true).put("tools", names).toString());
            }
            requestCount++;
            String trimmed = text == null ? "" : text.trim();
            if (trimmed.startsWith("[")) {
                JSONArray batch = new JSONArray(trimmed);
                JSONArray replies = new JSONArray();
                for (int i = 0; i < batch.length(); i++) {
                    JSONObject reply = handleRpc(batch.getJSONObject(i));
                    if (reply != null) replies.put(reply);
                }
                return out.put("status", replies.length() == 0 ? 202 : 200)
                        .put("body", replies.length() == 0 ? "" : replies.toString());
            }
            JSONObject reply = handleRpc(new JSONObject(trimmed.isEmpty() ? "{}" : trimmed));
            if (reply == null) return out.put("status", 202).put("body", "");
            return out.put("status", 200).put("body", reply.toString());
        } catch (Throwable t) {
            try {
                return out.put("status", 400).put("body", new JSONObject().put("error", String.valueOf(t.getMessage())).toString());
            } catch (Throwable ignored) {
                return out;
            }
        }
    }

    public void installCloudflaredAsync() {
        if (!installingCloudflared.compareAndSet(false, true)) {
            return;
        }
        cancelCloudflaredInstall = false;
        installProgressPct = 0;
        installStage = "Preparing cloudflared download…";
        addLog(installStage);
        pool.execute(() -> {
            try {
                File cf = CloudflaredInstaller.ensureInstalled(
                        this,
                        (pct, msg) -> {
                            installProgressPct = pct;
                            installStage = msg;
                            if (running) tunnelStatus = msg;
                        },
                        () -> cancelCloudflaredInstall);
                installProgressPct = 100;
                installStage = "cloudflared ready (" + CloudflaredInstaller.getInstalledVersion(this) + ")";
                addLog("In-app install ready: " + cf.getAbsolutePath());
                if (running && publicUrl.isEmpty() && tunnelProcess == null && relayClient == null) {
                    tunnelStatus = "cloudflared ready — tap Activate to start tunnel";
                }
            } catch (Throwable t) {
                installProgressPct = 0;
                installStage = "cloudflared install failed: " + t.getMessage();
                if (running) tunnelStatus = installStage;
                addLog(installStage);
            } finally {
                installingCloudflared.set(false);
            }
        });
    }

    public static JSONObject probeRelayHealth(String rawRelayUrl) {
        JSONObject res = new JSONObject();
        try {
            String clean = rawRelayUrl == null ? "" : rawRelayUrl.trim();
            while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
            if (!clean.startsWith("https://")) {
                return res.put("ok", false).put("error", "Relay URL must start with https://");
            }
            long t0 = System.currentTimeMillis();
            HttpURLConnection conn = (HttpURLConnection) new URL(clean + "/health").openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (stream != null) pipe(stream, buf);
            conn.disconnect();
            long ms = System.currentTimeMillis() - t0;
            String body = buf.toString("UTF-8");
            boolean ok = code == 200;
            res.put("ok", ok).put("httpStatus", code).put("latencyMs", ms).put("url", clean + "/health");
            try {
                JSONObject parsed = new JSONObject(body);
                res.put("service", parsed.optString("service", ""));
                res.put("protocolVersion", parsed.optString("protocolVersion", ""));
                if (parsed.has("ok")) res.put("ok", ok && parsed.optBoolean("ok", true));
            } catch (Throwable ignored) {
                if (body.length() > 240) body = body.substring(0, 240);
                res.put("body", body);
            }
            return res;
        } catch (Throwable t) {
            try {
                return res.put("ok", false).put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {
                return res;
            }
        }
    }

    private void launchTunnel(String namedToken) {
        pool.execute(() -> {
            try {
                OceanPaths paths = new OceanPaths(this);
                File cf = CloudflaredInstaller.binaryFile(this);
                if (!CloudflaredInstaller.isInstalled(this)) {
                    if (!installingCloudflared.compareAndSet(false, true)) {
                        tunnelStatus = "Waiting for in-app cloudflared install…";
                        addLog(tunnelStatus);
                        while (installingCloudflared.get() && running && !cancelCloudflaredInstall) {
                            try { Thread.sleep(250); } catch (InterruptedException ignored) { break; }
                        }
                    } else {
                        try {
                            cancelCloudflaredInstall = false;
                            installProgressPct = 0;
                            installStage = "Installing cloudflared internally…";
                            tunnelStatus = installStage;
                            addLog("cloudflared missing — installing internally from signed Ocean packages");
                            cf = CloudflaredInstaller.ensureInstalled(
                                    this,
                                    (pct, msg) -> {
                                        installProgressPct = pct;
                                        installStage = msg;
                                        tunnelStatus = msg;
                                    },
                                    () -> !running || cancelCloudflaredInstall);
                            installProgressPct = 100;
                            installStage = "cloudflared " + CloudflaredInstaller.getInstalledVersion(this) + " ready";
                            addLog("Installed cloudflared internally (SHA-256 verified)");
                        } finally {
                            installingCloudflared.set(false);
                        }
                    }
                }
                if (!running) return;
                if (!CloudflaredInstaller.isInstalled(this)) {
                    tunnelStatus = "cloudflared install incomplete — retry One-Tap Activate or run pkg install -y cloudflared";
                    addLog(tunnelStatus);
                    return;
                }
                List<String> cmd = new ArrayList<>();
                cmd.add(cf.getAbsolutePath());
                cmd.add("tunnel");
                cmd.add("--no-autoupdate");
                if (namedToken != null && !namedToken.trim().isEmpty()) {
                    cmd.add("run");
                    cmd.add("--token");
                    cmd.add(namedToken.trim());
                    tunnelStatus = "Connecting named Cloudflare Tunnel...";
                } else {
                    cmd.add("--url");
                    cmd.add("http://127.0.0.1:" + port);
                    tunnelStatus = "Creating Cloudflare Quick Tunnel...";
                }
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                pb.environment().put("PREFIX", paths.prefix().getAbsolutePath());
                pb.environment().put("HOME", paths.home().getAbsolutePath());
                pb.environment().put("TMPDIR", paths.temp().getAbsolutePath());
                tunnelProcess = pb.start();
                addLog("Launched cloudflared tunnel");
                try (BufferedReader br = new BufferedReader(new InputStreamReader(tunnelProcess.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        Matcher m = TRY_CF_PATTERN.matcher(line);
                        if (m.find()) {
                            publicUrl = m.group(0) + "/mcp";
                            tunnelStatus = "Live HTTPS tunnel ready";
                            addLog("HTTPS URL: " + publicUrl);
                            updateNotification("Live: " + publicUrl);
                        } else if (line.toLowerCase(Locale.ROOT).contains("registered tunnel connection")) {
                            tunnelStatus = "Named Cloudflare Tunnel live (use your tunnel hostname + /mcp)";
                            addLog("Named tunnel connected");
                        }
                    }
                }
                if (running) {
                    tunnelStatus = "Tunnel exited";
                }
            } catch (Throwable t) {
                tunnelStatus = "Tunnel failed: " + t.getMessage();
                addLog(tunnelStatus);
            } finally {
                tunnelProcess = null;
            }
        });
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String headerBlock = readHeaders(in);
            if (headerBlock.isEmpty()) return;
            String[] lines = headerBlock.split("\r\n");
            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) return;
            String method = reqLine[0].toUpperCase(Locale.ROOT);
            String path = reqLine[1].split("\\?", 2)[0];

            if ("OPTIONS".equals(method)) {
                send(out, 204, "text/plain", new byte[0]);
                return;
            }

            int contentLength = 0;
            String auth = "";
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx <= 0) continue;
                String k = lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT);
                String v = lines[i].substring(idx + 1).trim();
                if ("content-length".equals(k)) {
                    try {
                        contentLength = Integer.parseInt(v);
                    } catch (NumberFormatException nfe) {
                        sendJson(out, 400, new JSONObject().put("error", "Invalid Content-Length"));
                        return;
                    }
                    if (contentLength < 0 || contentLength > 64 * 1024 * 1024) {
                        sendJson(out, 400, new JSONObject().put("error", "Content-Length out of range"));
                        return;
                    }
                } else if ("authorization".equals(k)) auth = v;
            }

            String rawTarget = reqLine[1];
            if ("GET".equals(method) && "/health".equals(path)) {
                int provToolCount = ProviderTemplateRegistry.listConnectedTools(this).size();
                JSONObject h = new JSONObject()
                        .put("ok", true)
                        .put("service", "ocean-mcp-host")
                        .put("protocolVersion", PROTOCOL_VERSION)
                        .put("approvalMode", approvalMode)
                        .put("toolCount", buildTools().length())
                        .put("providerToolCount", provToolCount)
                        .put("connectedProviders", countConnectedProviders());
                sendJson(out, 200, h);
                return;
            }

            // OAuth / WebView redirect callback route on http://127.0.0.1:<port>/callback
            if ("GET".equals(method) && "/callback".equals(path)) {
                handleLoopbackCallback(out, rawTarget);
                return;
            }

            if (!authorized(auth)) {
                sendJson(out, 401, new JSONObject().put("error", "Unauthorized: provide Authorization: Bearer <token>"));
                return;
            }

            // Local OpenAI-compatible proxy routes for terminal & CLIs (raw cookies/tokens stay strictly in-process)
            if ("GET".equals(method) && "/v1/models".equals(path)) {
                sendJson(out, 200, listActiveProxyModels());
                return;
            }

            if ("GET".equals(method) && "/v1/quota".equals(path)) {
                sendJson(out, 200, getObservedQuotaSnapshot());
                return;
            }

            if ("POST".equals(method) && "/v1/chat/completions".equals(path)) {
                byte[] reqBody = readExact(in, contentLength);
                JSONObject proxyRes = proxyChatCompletions(new String(reqBody, StandardCharsets.UTF_8));
                int status = proxyRes.optInt("_status", 200);
                String bodyText = proxyRes.optString("_body", "{}");
                send(out, status, "application/json", bodyText.getBytes(StandardCharsets.UTF_8));
                return;
            }

            if (!"/mcp".equals(path)) {
                sendJson(out, 404, new JSONObject().put("error", "Routes: POST /mcp, GET /callback, GET /v1/models, POST /v1/chat/completions, GET /health"));
                return;
            }

            if ("GET".equals(method)) {
                JSONArray names = new JSONArray();
                JSONArray tools = buildTools();
                for (int i = 0; i < tools.length(); i++) names.put(tools.getJSONObject(i).getString("name"));
                sendJson(out, 200, new JSONObject().put("ok", true).put("tools", names));
                return;
            }

            if ("DELETE".equals(method)) {
                send(out, 204, "text/plain", new byte[0]);
                return;
            }

            byte[] body = readExact(in, contentLength);
            requestCount++;
            String text = new String(body, StandardCharsets.UTF_8);
            if (text.trim().startsWith("[")) {
                JSONArray batch = new JSONArray(text);
                JSONArray replies = new JSONArray();
                for (int i = 0; i < batch.length(); i++) {
                    JSONObject reply = handleRpc(batch.getJSONObject(i));
                    if (reply != null) replies.put(reply);
                }
                send(out, replies.length() == 0 ? 202 : 200, "application/json",
                        replies.length() == 0 ? new byte[0] : replies.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                JSONObject reply = handleRpc(new JSONObject(text));
                if (reply == null) send(out, 202, "text/plain", new byte[0]);
                else sendJson(out, 200, reply);
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean authorized(String header) {
        if (bearerToken.isEmpty() || !header.startsWith("Bearer ")) return false;
        byte[] a = header.substring(7).trim().getBytes(StandardCharsets.UTF_8);
        byte[] b = bearerToken.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    private static String negotiateProtocolVersion(String requested) {
        if (requested != null && !requested.isEmpty()) {
            for (String v : SUPPORTED_PROTOCOLS) {
                if (v.equals(requested)) return v;
            }
        }
        return PROTOCOL_VERSION;
    }

    private JSONObject handleRpc(JSONObject req) {
        boolean hasId = req.has("id") && !req.isNull("id");
        Object id = hasId ? req.opt("id") : null;
        String method = req.optString("method");
        JSONObject params = req.optJSONObject("params");
        if (params == null) params = new JSONObject();
        if (method.startsWith("notifications/") || "initialized".equals(method) || (!hasId && !method.isEmpty())) {
            return null;
        }
        try {
            JSONObject resp = new JSONObject().put("jsonrpc", "2.0").put("id", id == null ? JSONObject.NULL : id);
            if ("initialize".equals(method)) {
                String negotiated = negotiateProtocolVersion(params.optString("protocolVersion", PROTOCOL_VERSION));
                return resp.put("result", new JSONObject()
                        .put("protocolVersion", negotiated)
                        .put("capabilities", new JSONObject()
                                .put("tools", new JSONObject().put("listChanged", true))
                                .put("resources", new JSONObject().put("listChanged", false))
                                .put("prompts", new JSONObject().put("listChanged", false)))
                        .put("serverInfo", new JSONObject().put("name", "ocean-mcp-host").put("version", "1.1.0")));
            }
            if ("ping".equals(method)) return resp.put("result", new JSONObject());
            if ("tools/list".equals(method)) return resp.put("result", new JSONObject().put("tools", buildTools()));
            if ("resources/list".equals(method)) {
                JSONArray res = new JSONArray();
                for (JSONObject item : new OceanLibraryStore(this).list("all")) {
                    res.put(new JSONObject()
                            .put("uri", "ocean://library/" + item.optString("id"))
                            .put("name", item.optString("name"))
                            .put("mimeType", "2d-texture".equals(item.optString("category")) ? "image/png" : "application/octet-stream"));
                }
                return resp.put("result", new JSONObject().put("resources", res));
            }
            if ("resources/read".equals(method)) {
                String uri = params.optString("uri");
                if (uri.startsWith("ocean://library/")) {
                    String assetId = uri.substring("ocean://library/".length());
                    JSONObject item = new OceanLibraryStore(this).get(assetId);
                    if (item == null) {
                        return resp.put("error", new JSONObject().put("code", -32002).put("message", "Resource not found: " + uri));
                    }
                    File f = new File(item.optString("path"));
                    String mime = "2d-texture".equals(item.optString("category")) ? "image/png" : "application/octet-stream";
                    JSONObject content = new JSONObject().put("uri", uri).put("mimeType", mime);
                    if (f.isFile()) {
                        byte[] raw = readFileBytes(f);
                        if (mime.startsWith("text/") || f.getName().endsWith(".luau") || f.getName().endsWith(".json")) {
                            content.put("text", new String(raw, StandardCharsets.UTF_8));
                        } else {
                            content.put("blob", Base64.encodeToString(raw, Base64.NO_WRAP));
                        }
                    } else {
                        content.put("text", item.toString(2));
                    }
                    return resp.put("result", new JSONObject().put("contents", new JSONArray().put(content)));
                }
                return resp.put("error", new JSONObject().put("code", -32002).put("message", "Unsupported resource URI: " + uri));
            }
            if ("prompts/list".equals(method)) {
                return resp.put("result", new JSONObject().put("prompts", new JSONArray()
                        .put(new JSONObject().put("name", "ocean_vfx_workflow")
                                .put("description", "Inspect Ocean capabilities, bake 2D/3D VFX in batch, save to Library, and inspect live Viewport screenshots."))));
            }
            if ("prompts/get".equals(method)) {
                String pName = params.optString("name");
                if ("ocean_vfx_workflow".equals(pName)) {
                    return resp.put("result", new JSONObject()
                            .put("description", "Ocean Studio VFX & Terminal Workflow")
                            .put("messages", new JSONArray().put(new JSONObject()
                                    .put("role", "user")
                                    .put("content", new JSONObject()
                                            .put("type", "text")
                                            .put("text", "Start by calling ocean_capabilities to inspect available terminal, Flare VFX, Asset Library, Viewport, and connected provider tools. Use ocean_exec_batch for multi-step commands, save outputs to the Library, and verify visuals with ocean_viewport_render + ocean_viewport_screenshot.")))));
                }
                return resp.put("error", new JSONObject().put("code", -32602).put("message", "Prompt not found: " + pName));
            }
            if ("tools/call".equals(method)) {
                String name = params.optString("name");
                JSONObject args = params.optJSONObject("arguments");
                if (args == null) args = new JSONObject();
                addLog("tool: " + name);
                return resp.put("result", callTool(name, args));
            }
            return resp.put("error", new JSONObject().put("code", -32601).put("message", "Method not found: " + method));
        } catch (Throwable t) {
            try {
                return new JSONObject().put("jsonrpc", "2.0").put("id", id == null ? JSONObject.NULL : id)
                        .put("error", new JSONObject().put("code", -32000).put("message", String.valueOf(t.getMessage())));
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
    }

    private JSONObject callTool(String name, JSONObject args) throws Exception {
        OceanPaths paths = new OceanPaths(this);
        OceanLibraryStore lib = new OceanLibraryStore(this);

        if ("ocean_capabilities".equals(name)) {
            boolean cfReady = CloudflaredInstaller.isInstalled(this);
            JSONObject out = new JSONObject()
                    .put("server", "ocean-mcp-host")
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("supportedProtocolVersions", new JSONArray(SUPPORTED_PROTOCOLS))
                    .put("prefix", paths.prefix().getAbsolutePath())
                    .put("home", paths.home().getAbsolutePath())
                    .put("libraryDir", lib.root().getAbsolutePath())
                    .put("approvalMode", approvalMode)
                    .put("batchApproved", batchApproved)
                    .put("builtinToolCount", BUILTIN_TOOL_COUNT)
                    .put("relayBaseUrl", relayBaseUrl)
                    .put("publicMcpUrl", publicUrl)
                    .put("relayConnected", isRelayConnected())
                    .put("viewportAvailable", true)
                    .put("cloudflaredInstalled", cfReady)
                    .put("cloudflaredVersion", cfReady ? CloudflaredInstaller.getInstalledVersion(this) : "")
                    .put("cloudflaredAutoInstall", true)
                    .put("connectedProviderTools", ProviderTemplateRegistry.listConnectedTools(this).size())
                    .put("flareEngineReady", ensureFlareAssets().isFile());
            return textResult(out, false);
        }

        if ("ocean_approval_status".equals(name)) {
            return textResult(new JSONObject()
                    .put("mode", approvalMode)
                    .put("batchAllowed", batchApproved)
                    .put("fullSessionAllowed", "full-session".equals(approvalMode)), false);
        }

        if ("ocean_exec".equals(name)) {
            JSONObject r = execShell(args.optString("command"), args.optString("cwd"), args.optInt("timeoutSec", 60));
            return textResult(r, r.optInt("exitCode", 1) != 0);
        }

        if ("ocean_exec_batch".equals(name)) {
            if (!batchApproved) {
                return textResult(new JSONObject().put("error", "Batch execution disabled by user approval mode"), true);
            }
            JSONArray cmds = args.optJSONArray("commands");
            boolean stopOnError = args.optBoolean("stopOnError", true);
            JSONArray results = new JSONArray();
            boolean failed = false;
            if (cmds != null) {
                for (int i = 0; i < cmds.length(); i++) {
                    JSONObject r = execShell(cmds.getString(i), args.optString("cwd"), args.optInt("timeoutSec", 120));
                    results.put(r);
                    if (r.optInt("exitCode", 1) != 0) {
                        failed = true;
                        if (stopOnError) break;
                    }
                }
            }
            return textResult(new JSONObject().put("count", results.length()).put("failed", failed).put("results", results), failed);
        }

        if ("ocean_file_list".equals(name)) {
            File target = resolvePath(paths, args.optString("path", "."));
            JSONArray entries = new JSONArray();
            File[] list = target.listFiles();
            if (list != null) {
                for (File f : list) {
                    entries.put(new JSONObject().put("name", f.getName()).put("type", f.isDirectory() ? "dir" : "file").put("size", f.length()));
                }
            }
            return textResult(new JSONObject().put("path", target.getAbsolutePath()).put("entries", entries), false);
        }

        if ("ocean_file_read".equals(name)) {
            File target = resolvePath(paths, args.getString("path"));
            byte[] data = readFileBytes(target);
            boolean binary = args.optBoolean("binary", false);
            return textResult(new JSONObject()
                    .put("path", target.getAbsolutePath())
                    .put("size", data.length)
                    .put("encoding", binary ? "base64" : "utf8")
                    .put("content", binary ? Base64.encodeToString(data, Base64.NO_WRAP) : new String(data, StandardCharsets.UTF_8)), false);
        }

        if ("ocean_file_write".equals(name)) {
            File target = resolvePath(paths, args.getString("path"));
            if (target.getParentFile() != null) target.getParentFile().mkdirs();
            boolean isB64 = args.optBoolean("base64", false);
            byte[] data = isB64 ? Base64.decode(args.getString("content"), Base64.DEFAULT) : args.getString("content").getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(target)) { fos.write(data); }
            return textResult(new JSONObject().put("path", target.getAbsolutePath()).put("bytesWritten", data.length), false);
        }

        if ("ocean_library_save".equals(name)) {
            File src = resolvePath(paths, args.getString("path"));
            JSONObject saved = lib.save(src, args.optString("name"), args.optString("category"), args.optJSONArray("tags"));
            return textResult(saved, false);
        }

        if ("ocean_library_list".equals(name)) {
            List<JSONObject> items = lib.list(args.optString("category", "all"));
            JSONArray arr = new JSONArray();
            for (JSONObject o : items) arr.put(o);
            return textResult(new JSONObject().put("count", arr.length()).put("items", arr), false);
        }

        if ("ocean_library_get".equals(name)) {
            JSONObject item = lib.get(args.getString("id"));
            if (item == null) return textResult(new JSONObject().put("error", "Asset not found"), true);
            JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", item.toString(2)));
            if (args.optBoolean("includeData", false)) {
                File f = new File(item.optString("path"));
                if (f.isFile()) {
                    String b64 = Base64.encodeToString(readFileBytes(f), Base64.NO_WRAP);
                    if (f.getName().toLowerCase(Locale.ROOT).endsWith(".png")) {
                        content.put(new JSONObject().put("type", "image").put("data", b64).put("mimeType", "image/png"));
                    }
                }
            }
            return new JSONObject().put("content", content);
        }

        if ("ocean_flare_bake_texture".equals(name)) {
            File out = args.has("out") && !args.optString("out").isEmpty()
                    ? resolvePath(paths, args.getString("out"))
                    : new File(lib.root(), "flare_" + args.getString("type") + "_" + System.currentTimeMillis() + ".png");
            JSONObject res = runFlare(paths, "texture", "--type", args.getString("type"),
                    "--size", String.valueOf(args.optInt("size", 512)),
                    "--color", args.optString("color", "#8B5CF6"),
                    "--core", args.optString("core", "#FFFFFF"),
                    "--seed", String.valueOf(args.optInt("seed", 1)),
                    "--out", out.getAbsolutePath());
            if (args.optBoolean("saveToLibrary", true)) {
                res.put("libraryAsset", lib.save(out, out.getName(), "2d-texture", new JSONArray().put("flare").put(args.getString("type"))));
            }
            String b64 = Base64.encodeToString(readFileBytes(out), Base64.NO_WRAP);
            return new JSONObject().put("content", new JSONArray()
                    .put(new JSONObject().put("type", "text").put("text", res.toString(2)))
                    .put(new JSONObject().put("type", "image").put("data", b64).put("mimeType", "image/png")));
        }

        if ("ocean_flare_bake_mesh".equals(name)) {
            String fmt = args.optString("format", "glb");
            File out = args.has("out") && !args.optString("out").isEmpty()
                    ? resolvePath(paths, args.getString("out"))
                    : new File(lib.root(), "flare_" + args.getString("shape") + "_" + System.currentTimeMillis() + "." + fmt);
            JSONObject res = runFlare(paths, "mesh", "--shape", args.getString("shape"),
                    "--format", fmt,
                    "--twist", String.valueOf(args.optDouble("twist", 45)),
                    "--segments", String.valueOf(args.optInt("segments", 48)),
                    "--color", args.optString("color", "#8B5CF6"),
                    "--out", out.getAbsolutePath());
            if (args.optBoolean("saveToLibrary", true)) {
                res.put("libraryAsset", lib.save(out, out.getName(), "3d-mesh", new JSONArray().put("flare").put(args.getString("shape")).put(fmt)));
            }
            return textResult(res, false);
        }

        if ("ocean_flare_alpha".equals(name)) {
            JSONObject res = runFlare(paths, "alpha",
                    "--in", resolvePath(paths, args.getString("input")).getAbsolutePath(),
                    "--out", resolvePath(paths, args.getString("output")).getAbsolutePath(),
                    "--threshold", String.valueOf(args.optDouble("threshold", 0.04)),
                    "--boost", String.valueOf(args.optDouble("boost", 1.25)));
            return textResult(res, false);
        }

        if ("ocean_flare_luau".equals(name)) {
            String nm = args.getString("name");
            File out = args.has("out") && !args.optString("out").isEmpty()
                    ? resolvePath(paths, args.getString("out"))
                    : new File(lib.root(), nm.replaceAll("[^A-Za-z0-9_-]+", "_") + ".luau");
            List<String> cli = new ArrayList<>();
            cli.add("luau"); cli.add("--name"); cli.add(nm);
            cli.add("--texture-id"); cli.add(args.optString("textureId", "rbxassetid://0"));
            cli.add("--mesh-id"); cli.add(args.optString("meshId", "rbxassetid://0"));
            cli.add("--color"); cli.add(args.optString("color", "#8B5CF6"));
            if (args.optBoolean("flipbook", false)) cli.add("--flipbook");
            cli.add("--out"); cli.add(out.getAbsolutePath());
            JSONObject res = runFlare(paths, cli.toArray(new String[0]));
            if (args.optBoolean("saveToLibrary", true)) {
                res.put("libraryAsset", lib.save(out, out.getName(), "vfx-script", new JSONArray().put("flare").put("luau")));
            }
            return textResult(res, false);
        }

        if ("ocean_viewport_render".equals(name)) {
            String target = args.getString("path");
            JSONObject found = lib.get(target);
            if (found != null) target = found.optString("path");
            else target = resolvePath(paths, target).getAbsolutePath();
            JSONObject payload = new JSONObject(args.toString()).put("path", target);
            JSONObject res = OceanViewportActivity.control(this, "render", payload);
            return textResult(res, !res.optBoolean("ok", false));
        }

        if ("ocean_viewport_control".equals(name)) {
            String action = args.optString("action", "status");
            JSONObject res = OceanViewportActivity.control(this, action, args);
            return textResult(res, !res.optBoolean("ok", false));
        }

        if ("ocean_viewport_screenshot".equals(name)) {
            JSONObject res = OceanViewportActivity.captureScreenshot();
            if (res.optBoolean("ok", false) && res.has("pngBase64")) {
                return new JSONObject().put("content", new JSONArray()
                        .put(new JSONObject().put("type", "text").put("text", new JSONObject().put("ok", true).put("width", res.optInt("width")).put("height", res.optInt("height")).toString()))
                        .put(new JSONObject().put("type", "image").put("data", res.getString("pngBase64")).put("mimeType", "image/png")));
            }
            return textResult(res, true);
        }

        // Dynamic connected provider tools exposed from ProviderTemplateRegistry
        for (ProviderTemplateRegistry.ConnectedTool ct : ProviderTemplateRegistry.listConnectedTools(this)) {
            if (ct.spec.name.equals(name)) {
                return callProviderTool(ct, args);
            }
        }

        return textResult(new JSONObject().put("error", "Unknown tool: " + name), true);
    }

    private int countConnectedProviders() {
        int count = 0;
        for (ProviderConnection c : new ProviderConnectionStore(this).listAll()) {
            if (c.status == ConnectionStatus.CONNECTED) count++;
        }
        return count;
    }

    private void handleLoopbackCallback(OutputStream out, String rawTarget) throws IOException {
        try {
            Uri uri = Uri.parse("http://127.0.0.1:" + port + rawTarget);
            String state = uri.getQueryParameter("state");
            String code = uri.getQueryParameter("code");
            String error = uri.getQueryParameter("error");
            if (state == null || state.trim().isEmpty()) {
                byte[] b = "<html><body style='font-family:sans-serif;background:#0B0F11;color:#EF6B6B;padding:32px;'><h2>Missing state parameter</h2></body></html>".getBytes(StandardCharsets.UTF_8);
                send(out, 400, "text/html; charset=utf-8", b);
                return;
            }
            AuthSessionManager mgr = new AuthSessionManager(this);
            AuthTransaction tx = mgr.getTransactionByState(state);
            if (tx == null || tx.replayConsumed) {
                byte[] b = "<html><body style='font-family:sans-serif;background:#0B0F11;color:#EF6B6B;padding:32px;'><h2>Invalid or expired callback state</h2></body></html>".getBytes(StandardCharsets.UTF_8);
                send(out, 400, "text/html; charset=utf-8", b);
                return;
            }
            if (error != null && !error.isEmpty()) {
                mgr.updatePhase(tx.id, AuthTransaction.PHASE_FAILED);
                addLog("Callback error for " + tx.providerId + ": " + error);
            } else if (code != null && !code.isEmpty()) {
                mgr.updatePhase(tx.id, AuthTransaction.PHASE_CODE_RECEIVED);
                addLog("Callback received for " + tx.providerId);
                Intent forward = new Intent(this, studio.ocean.app.providers.ProvidersConnectActivity.class);
                forward.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                forward.setData(uri);
                try { startActivity(forward); } catch (Throwable ignored) {}
            }
            byte[] okHtml = ("<html><body style='font-family:sans-serif;text-align:center;padding:40px;background:#0B0F11;color:#F1F5F7;'>"
                    + "<h2 style='color:#2ED4A7;'>Ocean Studio Callback Received</h2>"
                    + "<p style='color:#8C9AA2;'>You can return to Ocean Studio while your connection finishes verifying.</p>"
                    + "</body></html>").getBytes(StandardCharsets.UTF_8);
            send(out, 200, "text/html; charset=utf-8", okHtml);
        } catch (Throwable t) {
            send(out, 400, "application/json", "{\"error\":\"Invalid callback request\"}".getBytes(StandardCharsets.UTF_8));
        }
    }

    private JSONObject getObservedQuotaSnapshot() throws Exception {
        JSONObject providers = new JSONObject();
        for (java.util.Map.Entry<String, JSONObject> e : observedQuota.entrySet()) {
            providers.put(e.getKey(), e.getValue());
        }
        return new JSONObject()
                .put("source", "observed-upstream-response-headers")
                .put("note", "Populated strictly from real HTTP rate-limit headers returned during API calls.")
                .put("providers", providers);
    }

    private void recordRateLimitHeaders(String providerId, HttpURLConnection conn) {
        try {
            String remReq = conn.getHeaderField("x-ratelimit-remaining-requests");
            String remTok = conn.getHeaderField("x-ratelimit-remaining-tokens");
            String remGen = conn.getHeaderField("x-ratelimit-remaining");
            String limit = conn.getHeaderField("x-ratelimit-limit");
            String reset = conn.getHeaderField("x-ratelimit-reset");
            String retry = conn.getHeaderField("retry-after");
            if (remReq == null && remTok == null && remGen == null && limit == null && reset == null && retry == null) {
                return;
            }
            JSONObject snap = new JSONObject().put("observedAtEpochMs", System.currentTimeMillis());
            if (remReq != null) snap.put("remainingRequests", remReq);
            if (remTok != null) snap.put("remainingTokens", remTok);
            if (remGen != null) snap.put("remaining", remGen);
            if (limit != null) snap.put("limit", limit);
            if (reset != null) snap.put("reset", reset);
            if (retry != null) snap.put("retryAfter", retry);
            observedQuota.put(providerId, snap);
        } catch (Throwable ignored) {}
    }

    private JSONObject listActiveProxyModels() throws Exception {
        long now = System.currentTimeMillis();
        if (modelsCache != null && (now - modelsCacheAtMs) < 60_000L) {
            return modelsCache;
        }
        JSONArray data = new JSONArray();
        for (ProviderConnection c : new ProviderConnectionStore(this).listAll()) {
            if (c.status != ConnectionStatus.CONNECTED) continue;
            boolean isCookie = c.scopes != null && c.scopes.contains("session:cookie");
            ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(this, c.providerId);
            String keyHdr = tmpl != null ? tmpl.apiKeyHeader : "Authorization";
            boolean addedLive = false;
            if (!isCookie && c.baseUrl != null && !c.baseUrl.isEmpty() && c.baseUrl.contains("/v1")) {
                try {
                    String base = c.baseUrl.endsWith("/") ? c.baseUrl.substring(0, c.baseUrl.length() - 1) : c.baseUrl;
                    String target = base.endsWith("/models") ? base : base + "/models";
                    boolean isLoopback = target.startsWith("http://127.0.0.1:") || target.startsWith("http://localhost:");
                    if (target.startsWith("https://") || isLoopback) {
                        HttpURLConnection http = (HttpURLConnection) (isLoopback
                                ? new URL(target).openConnection(Proxy.NO_PROXY)
                                : new URL(target).openConnection());
                        http.setRequestMethod("GET");
                        http.setInstanceFollowRedirects(false);
                        http.setConnectTimeout(6000);
                        http.setReadTimeout(8000);
                        http.setRequestProperty("Accept", "application/json");
                        if (applyConnectionAuth(c, http, keyHdr) && http.getResponseCode() == 200) {
                            recordRateLimitHeaders(c.providerId, http);
                            ByteArrayOutputStream buf = new ByteArrayOutputStream();
                            pipe(http.getInputStream(), buf);
                            JSONObject resp = new JSONObject(buf.toString("UTF-8"));
                            JSONArray arr = resp.optJSONArray("data");
                            if (arr != null && arr.length() > 0) {
                                for (int i = 0; i < Math.min(arr.length(), 100); i++) {
                                    JSONObject m = arr.optJSONObject(i);
                                    if (m != null && m.has("id")) {
                                        data.put(new JSONObject()
                                                .put("id", m.getString("id"))
                                                .put("object", "model")
                                                .put("owned_by", c.providerId)
                                                .put("live", true));
                                    }
                                }
                                addedLive = true;
                            }
                        }
                        http.disconnect();
                    }
                } catch (Throwable ignored) {}
            }
            if (!addedLive) {
                data.put(new JSONObject()
                        .put("id", (c.selectedModel == null || c.selectedModel.isEmpty()) ? c.providerId : c.selectedModel)
                        .put("object", "model")
                        .put("owned_by", c.providerId)
                        .put("strategy", c.strategy != null ? c.strategy.name() : "UNKNOWN")
                        .put("live", false));
            }
        }
        JSONObject result = new JSONObject().put("object", "list").put("data", data);
        modelsCache = result;
        modelsCacheAtMs = now;
        return result;
    }

    private JSONObject proxyChatCompletions(String rawBody) {
        JSONObject out = new JSONObject();
        try {
            JSONObject req = new JSONObject(rawBody == null || rawBody.trim().isEmpty() ? "{}" : rawBody);
            String requestedModel = req.optString("model", "").trim();
            ProviderConnectionStore store = new ProviderConnectionStore(this);
            ProviderConnection chosen = null;
            for (ProviderConnection c : store.listAll()) {
                if (c.status != ConnectionStatus.CONNECTED) continue;
                boolean isCookie = c.scopes != null && c.scopes.contains("session:cookie");
                if (isCookie) continue; // Browser web cookies cannot authorize /v1/chat/completions APIs
                if (c.baseUrl == null || c.baseUrl.isEmpty()) continue;
                if (!requestedModel.isEmpty() && requestedModel.equals(c.selectedModel)) {
                    chosen = c;
                    break;
                }
                if (chosen == null && (c.baseUrl.contains("/v1") || c.baseUrl.contains("openai")
                        || c.baseUrl.contains("groq") || c.baseUrl.contains("deepseek")
                        || c.baseUrl.contains("mistral") || c.baseUrl.contains("openrouter"))) {
                    chosen = c;
                }
            }
            if (chosen == null) {
                return out.put("_status", 503).put("_body", new JSONObject()
                        .put("error", "No connected API-Key/OAuth OpenAI-compatible provider active (browser cookies cannot call /v1/chat/completions).").toString());
            }
            ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(this, chosen.providerId);
            String keyHdr = tmpl != null ? tmpl.apiKeyHeader : "Authorization";
            String base = chosen.baseUrl.endsWith("/") ? chosen.baseUrl.substring(0, chosen.baseUrl.length() - 1) : chosen.baseUrl;
            String target = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
            boolean isLoopback = target.startsWith("http://127.0.0.1:") || target.startsWith("http://localhost:");
            if (!target.startsWith("https://") && !isLoopback) {
                return out.put("_status", 400).put("_body", new JSONObject().put("error", "Upstream must use HTTPS or loopback").toString());
            }
            HttpURLConnection conn = (HttpURLConnection) (isLoopback
                    ? new URL(target).openConnection(Proxy.NO_PROXY)
                    : new URL(target).openConnection());
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            if (!applyConnectionAuth(chosen, conn, keyHdr)) {
                conn.disconnect();
                return out.put("_status", 401).put("_body", new JSONObject().put("error", "Provider credentials unavailable in Keystore").toString());
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(req.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            recordRateLimitHeaders(chosen.providerId, conn);
            InputStream stream = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (stream != null) pipe(stream, buf);
            conn.disconnect();
            return out.put("_status", code).put("_body", buf.toString("UTF-8"));
        } catch (Throwable t) {
            try {
                return out.put("_status", 502).put("_body", new JSONObject().put("error", String.valueOf(t.getMessage())).toString());
            } catch (Throwable ignored) {
                return out;
            }
        }
    }

    private JSONObject callProviderTool(ProviderTemplateRegistry.ConnectedTool ct, JSONObject args) throws Exception {
        ProviderConnection connObj = new ProviderConnectionStore(this).findByProviderId(ct.providerId);
        if (connObj == null || connObj.status != ConnectionStatus.CONNECTED) {
            return textResult(new JSONObject().put("error", "Provider not connected: " + ct.providerId), true);
        }
        String base = ct.baseUrl == null ? "" : ct.baseUrl.trim();
        String resolvedPath = ct.spec.path;
        if (args != null) {
            java.util.Iterator<String> keys = args.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String placeholder = "{" + k + "}";
                if (resolvedPath.contains(placeholder)) {
                    resolvedPath = resolvedPath.replace(placeholder, java.net.URLEncoder.encode(args.optString(k, ""), "UTF-8"));
                }
            }
        }
        String cleanBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String target = resolvedPath.startsWith("http") ? resolvedPath : (cleanBase + resolvedPath);
        if (target.isEmpty()) {
            return textResult(new JSONObject().put("error", "No API base URL configured for " + ct.providerName), true);
        }
        boolean isLoopback = target.startsWith("http://127.0.0.1:") || target.startsWith("http://localhost:");
        if (!target.startsWith("https://") && !isLoopback) {
            return textResult(new JSONObject().put("error", "Blocked non-HTTPS upstream URL"), true);
        }

        byte[] payloadBytes = ("POST".equals(ct.spec.method) && args != null && args.has("body"))
                ? args.get("body").toString().getBytes(StandardCharsets.UTF_8) : null;
        boolean mutating = "POST".equals(ct.spec.method) || "PUT".equals(ct.spec.method)
                || "PATCH".equals(ct.spec.method) || "DELETE".equals(ct.spec.method);

        int code = 0;
        String responseText = "";
        int maxAttempts = (ct.supportsCsrf && mutating) ? 2 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            HttpURLConnection http = (HttpURLConnection) (isLoopback
                    ? new URL(target).openConnection(Proxy.NO_PROXY)
                    : new URL(target).openConnection());
            http.setRequestMethod(ct.spec.method);
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(10000);
            http.setReadTimeout(20000);
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("User-Agent", "OceanStudio-MCP/1.1");
            if (ct.supportsCsrf) {
                String cachedCsrf = csrfTokens.get(ct.providerId);
                if (cachedCsrf != null && !cachedCsrf.isEmpty()) {
                    http.setRequestProperty("X-CSRF-TOKEN", cachedCsrf);
                }
            }
            if (!applyConnectionAuth(connObj, http, ct.apiKeyHeader)) {
                http.disconnect();
                return textResult(new JSONObject().put("error", "Could not decrypt provider credentials from Android Keystore"), true);
            }
            if (payloadBytes != null) {
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = http.getOutputStream()) {
                    os.write(payloadBytes);
                }
            }
            code = http.getResponseCode();
            recordRateLimitHeaders(ct.providerId, http);
            String newCsrf = http.getHeaderField("x-csrf-token");
            if (ct.supportsCsrf && newCsrf != null && !newCsrf.trim().isEmpty()) {
                csrfTokens.put(ct.providerId, newCsrf.trim());
            }
            if (code == 403 && ct.supportsCsrf && mutating && newCsrf != null && !newCsrf.trim().isEmpty() && attempt + 1 < maxAttempts) {
                http.disconnect();
                continue; // RoStudio/noblox X-CSRF-TOKEN 403-challenge-retry handshake
            }
            InputStream in = code >= 200 && code < 400 ? http.getInputStream() : http.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) pipe(in, buf);
            http.disconnect();
            responseText = buf.toString("UTF-8");
            break;
        }
        if (responseText.length() > 65536) responseText = responseText.substring(0, 65536) + "\n...[truncated]";
        JSONObject result = new JSONObject()
                .put("provider", ct.providerName)
                .put("tool", ct.spec.name)
                .put("httpStatus", code)
                .put("response", responseText);
        return textResult(result, code < 200 || code >= 300);
    }

    private boolean applyConnectionAuth(ProviderConnection connObj, HttpURLConnection http, String apiKeyHeader) {
        if (connObj.credentialRef == null || connObj.credentialRef.isEmpty()) return false;
        if (connObj.credentialRef.startsWith("fallback_session_")) {
            boolean isCookie = connObj.scopes != null && connObj.scopes.contains("session:cookie");
            return SessionCookieFallback.applyAuthHeader(this, connObj.providerId, http,
                    isCookie ? ProviderTemplateRegistry.VERIFY_COOKIE_SESSION : ProviderTemplateRegistry.VERIFY_BEARER_API);
        }
        String secret = new CredentialVault(this).retrieve(connObj.credentialRef);
        if (secret == null || secret.isEmpty()) return false;
        String hdr = (apiKeyHeader == null || apiKeyHeader.isEmpty()) ? "Authorization" : apiKeyHeader;
        if ("Authorization".equalsIgnoreCase(hdr)) {
            http.setRequestProperty("Authorization", secret.toLowerCase(Locale.ROOT).startsWith("bearer ") ? secret : "Bearer " + secret);
        } else {
            http.setRequestProperty(hdr, secret);
        }
        return true;
    }

    private JSONObject execShell(String command, String cwd, int timeoutSec) throws Exception {
        OceanPaths paths = new OceanPaths(this);
        File sh = new File(paths.prefix(), "bin/bash");
        if (!sh.isFile()) sh = new File(paths.prefix(), "bin/sh");
        if (!sh.isFile()) sh = new File("/system/bin/sh");
        ProcessBuilder pb = new ProcessBuilder(sh.getAbsolutePath(), "-c", command);
        File dir = (cwd == null || cwd.isEmpty()) ? paths.home() : resolvePath(paths, cwd);
        if (dir.isDirectory()) pb.directory(dir);
        pb.environment().put("PREFIX", paths.prefix().getAbsolutePath());
        pb.environment().put("HOME", paths.home().getAbsolutePath());
        pb.environment().put("PATH", paths.home().getAbsolutePath() + "/.local/bin:" + paths.prefix().getAbsolutePath() + "/bin:/system/bin");
        pb.environment().put("TMPDIR", paths.temp().getAbsolutePath());
        pb.environment().put("TMP", paths.temp().getAbsolutePath());
        pb.environment().put("TEMP", paths.temp().getAbsolutePath());
        pb.environment().put("LD_LIBRARY_PATH", paths.home().getAbsolutePath() + "/.local/lib");

        long started = System.currentTimeMillis();
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        boolean[] outTrunc = new boolean[]{false};
        boolean[] errTrunc = new boolean[]{false};
        Thread t1 = new Thread(() -> pipeCapped(proc.getInputStream(), outBuf, MAX_OUTPUT_BYTES, outTrunc));
        Thread t2 = new Thread(() -> pipeCapped(proc.getErrorStream(), errBuf, MAX_OUTPUT_BYTES, errTrunc));
        t1.start(); t2.start();
        boolean done = proc.waitFor(Math.max(1, Math.min(600, timeoutSec)), TimeUnit.SECONDS);
        int code = done ? proc.exitValue() : 124;
        if (!done) proc.destroyForcibly();
        t1.join(1000); t2.join(1000);
        return new JSONObject()
                .put("command", command)
                .put("exitCode", code)
                .put("timedOut", !done)
                .put("stdout", outBuf.toString("UTF-8"))
                .put("stderr", errBuf.toString("UTF-8"))
                .put("stdoutTruncated", outTrunc[0])
                .put("stderrTruncated", errTrunc[0])
                .put("durationMs", System.currentTimeMillis() - started);
    }

    private File ensureFlareAssets() {
        OceanPaths paths = new OceanPaths(this);
        File dir = new File(paths.home(), ".ocean-flare");
        dir.mkdirs();
        File engine = new File(dir, "flare_engine.py");
        if (!engine.isFile()) {
            for (String f : new String[]{"flare_engine.py", "MeshBaker.java", "SKILL.md"}) {
                try (InputStream in = getAssets().open("ocean/flare/" + f);
                     FileOutputStream out = new FileOutputStream(new File(dir, f))) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                } catch (Throwable ignored) {}
            }
        }
        return engine;
    }

    private JSONObject runFlare(OceanPaths paths, String... flareArgs) throws Exception {
        File engine = ensureFlareAssets();
        File py = new File(paths.prefix(), "bin/python3");
        if (!py.isFile()) py = new File(paths.prefix(), "bin/python");
        if (!py.isFile()) {
            throw new IOException("Python 3 not installed in Ocean Terminal yet. Run: pkg install -y python");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(py.getAbsolutePath());
        cmd.add(engine.getAbsolutePath());
        Collections.addAll(cmd, flareArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("PREFIX", paths.prefix().getAbsolutePath());
        pb.environment().put("HOME", paths.home().getAbsolutePath());
        pb.environment().put("PATH", paths.home().getAbsolutePath() + "/.local/bin:" + paths.prefix().getAbsolutePath() + "/bin:/system/bin");
        pb.environment().put("TMPDIR", paths.temp().getAbsolutePath());
        pb.environment().put("TMP", paths.temp().getAbsolutePath());
        pb.environment().put("TEMP", paths.temp().getAbsolutePath());
        pb.environment().put("LD_LIBRARY_PATH", paths.home().getAbsolutePath() + "/.local/lib");
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread t1 = new Thread(() -> pipe(proc.getInputStream(), outBuf));
        Thread t2 = new Thread(() -> pipe(proc.getErrorStream(), errBuf));
        t1.start(); t2.start();
        boolean done = proc.waitFor(120, TimeUnit.SECONDS);
        if (!done) {
            proc.destroyForcibly();
            t1.join(1000); t2.join(1000);
            throw new IOException("ocean-flare timed out after 120s");
        }
        t1.join(1000); t2.join(1000);
        if (proc.exitValue() != 0) {
            throw new IOException(errBuf.toString("UTF-8").trim());
        }
        return new JSONObject(outBuf.toString("UTF-8"));
    }

    private static File resolvePath(OceanPaths paths, String p) {
        File f = new File(p);
        return f.isAbsolute() ? f : new File(paths.home(), p);
    }

    private JSONArray buildTools() throws Exception {
        JSONArray tools = new JSONArray()
                .put(tool("ocean_capabilities", "Inspect Ocean Terminal tools, Flare VFX capabilities, approval mode, relay status, Library path, and Viewport availability.", new JSONObject(), new String[0]))
                .put(tool("ocean_approval_status", "Check current batch/session approval policy.", new JSONObject(), new String[0]))
                .put(tool("ocean_exec", "Run a shell command in Ocean Terminal.", new JSONObject()
                        .put("command", strSchema("Shell command to execute"))
                        .put("cwd", strSchema("Optional working directory"))
                        .put("timeoutSec", numSchema("Optional timeout in seconds (default 60, max 600)")),
                        new String[]{"command"}))
                .put(tool("ocean_exec_batch", "Run multiple shell commands under ONE batch approval.", new JSONObject()
                        .put("commands", new JSONObject().put("type", "array").put("items", strSchema("Shell command")))
                        .put("cwd", strSchema("Optional working directory"))
                        .put("timeoutSec", numSchema("Optional timeout per command in seconds (default 120, max 600)"))
                        .put("stopOnError", boolSchema("Stop remaining commands on first non-zero exit (default true)")),
                        new String[]{"commands"}))
                .put(tool("ocean_file_list", "List workspace files.", new JSONObject()
                        .put("path", strSchema("Directory path (default '.')")),
                        new String[0]))
                .put(tool("ocean_file_read", "Read a file (UTF-8 text or base64 binary).", new JSONObject()
                        .put("path", strSchema("File path"))
                        .put("binary", boolSchema("If true, return base64-encoded bytes")),
                        new String[]{"path"}))
                .put(tool("ocean_file_write", "Write a file (UTF-8 text or base64 binary).", new JSONObject()
                        .put("path", strSchema("File path"))
                        .put("content", strSchema("File content"))
                        .put("base64", boolSchema("If true, decode content as base64")),
                        new String[]{"path", "content"}))
                .put(tool("ocean_library_save", "Save a terminal file into the persistent Asset Library.", new JSONObject()
                        .put("path", strSchema("File path"))
                        .put("name", strSchema("Display name"))
                        .put("category", strSchema("Optional category (e.g. 2d-texture, 3d-mesh, vfx-script)"))
                        .put("tags", new JSONObject().put("type", "array").put("items", strSchema("Tag"))),
                        new String[]{"path"}))
                .put(tool("ocean_library_list", "List Asset Library items.", new JSONObject()
                        .put("category", strSchema("Optional category filter (default all)")),
                        new String[0]))
                .put(tool("ocean_library_get", "Get Asset Library item metadata and optional PNG image data.", new JSONObject()
                        .put("id", strSchema("Asset id"))
                        .put("includeData", boolSchema("If true, include base64 PNG image content")),
                        new String[]{"id"}))
                .put(tool("ocean_flare_bake_texture", "Bake transparent RGBA PNG VFX decal or 4x4 flipbook (zero external deps).", new JSONObject()
                        .put("type", strSchema("shockwave|slash|orb|ring|fire|smoke|lightning|flipbook4x4"))
                        .put("size", numSchema("Texture size in pixels (default 512)"))
                        .put("color", strSchema("Hex color (default #8B5CF6)"))
                        .put("core", strSchema("Core hex color (default #FFFFFF)"))
                        .put("seed", numSchema("Random seed (default 1)"))
                        .put("out", strSchema("Optional output PNG path"))
                        .put("saveToLibrary", boolSchema("Save result to Asset Library (default true)")),
                        new String[]{"type"}))
                .put(tool("ocean_flare_bake_mesh", "Bake procedural 3D VFX mesh (.glb or .obj).", new JSONObject()
                        .put("shape", strSchema("slash|tornado|dome|lightning|spiral|ring|crystal|beam"))
                        .put("format", strSchema("glb|obj (default glb)"))
                        .put("twist", numSchema("Twist angle in degrees (default 45)"))
                        .put("segments", numSchema("Mesh segments (default 48)"))
                        .put("color", strSchema("Hex color (default #8B5CF6)"))
                        .put("out", strSchema("Optional output file path"))
                        .put("saveToLibrary", boolSchema("Save result to Asset Library (default true)")),
                        new String[]{"shape"}))
                .put(tool("ocean_flare_alpha", "Extract transparent alpha from a black-background PNG.", new JSONObject()
                        .put("input", strSchema("Input PNG path"))
                        .put("output", strSchema("Output PNG path"))
                        .put("threshold", numSchema("Black threshold (default 0.04)"))
                        .put("boost", numSchema("Alpha boost factor (default 1.25)")),
                        new String[]{"input", "output"}))
                .put(tool("ocean_flare_luau", "Generate Roblox Studio Luau VFX assembly script.", new JSONObject()
                        .put("name", strSchema("Effect name"))
                        .put("textureId", strSchema("rbxassetid://..."))
                        .put("meshId", strSchema("Optional rbxassetid://..."))
                        .put("color", strSchema("Hex color (default #8B5CF6)"))
                        .put("flipbook", boolSchema("Enable flipbook mode"))
                        .put("out", strSchema("Optional output .luau path"))
                        .put("saveToLibrary", boolSchema("Save result to Asset Library (default true)")),
                        new String[]{"name"}))
                .put(tool("ocean_viewport_render", "Open and render a 2D PNG/JPG/WebP or 3D OBJ/GLB in the live native Ocean Viewport.", new JSONObject()
                        .put("path", strSchema("Asset id or file path")),
                        new String[]{"path"}))
                .put(tool("ocean_viewport_control", "Control the active Ocean Viewport (status, reset, wireframe, solid, rotate, zoom, flipbook).", new JSONObject()
                        .put("action", strSchema("status|reset|wireframe|solid|rotate|zoom|flipbook"))
                        .put("pitch", numSchema("Rotation pitch delta (for action=rotate)"))
                        .put("yaw", numSchema("Rotation yaw delta (for action=rotate)"))
                        .put("delta", numSchema("Zoom delta (for action=zoom)")),
                        new String[]{"action"}))
                .put(tool("ocean_viewport_screenshot", "Capture live PNG screenshot of Ocean Viewport for visual inspection.", new JSONObject(), new String[0]));

        for (ProviderTemplateRegistry.ConnectedTool ct : ProviderTemplateRegistry.listConnectedTools(this)) {
            JSONObject props = new JSONObject();
            if ("POST".equals(ct.spec.method)) {
                props.put("body", new JSONObject().put("type", "object").put("description", "JSON request payload"));
            }
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^}]+)\\}").matcher(ct.spec.path);
            while (m.find()) {
                props.put(m.group(1), strSchema("Path/query value for " + m.group(1)));
            }
            tools.put(tool(ct.spec.name, "[" + ct.providerName + "] " + ct.spec.description, props, new String[0]));
        }
        return tools;
    }

    private static JSONObject tool(String name, String desc, JSONObject props, String[] required) throws Exception {
        JSONObject schema = new JSONObject().put("type", "object").put("properties", props);
        if (required != null && required.length > 0) {
            schema.put("required", new JSONArray(required));
        }
        return new JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("inputSchema", schema);
    }

    private static JSONObject strSchema(String desc) throws Exception {
        return new JSONObject().put("type", "string").put("description", desc);
    }

    private static JSONObject numSchema(String desc) throws Exception {
        return new JSONObject().put("type", "number").put("description", desc);
    }

    private static JSONObject boolSchema(String desc) throws Exception {
        return new JSONObject().put("type", "boolean").put("description", desc);
    }

    private static JSONObject textResult(JSONObject obj, boolean isError) throws Exception {
        JSONObject out = new JSONObject().put("content", new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", obj.toString(2))));
        if (isError) out.put("isError", true);
        return out;
    }

    private static void pipe(InputStream in, OutputStream out) {
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        } catch (Throwable ignored) {}
    }

    private static void pipeCapped(InputStream in, ByteArrayOutputStream out, int maxBytes, boolean[] truncated) {
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                int remaining = maxBytes - out.size();
                if (remaining > 0) {
                    out.write(buf, 0, Math.min(n, remaining));
                    if (n > remaining) truncated[0] = true;
                } else {
                    truncated[0] = true;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static String readHeaders(InputStream in) throws IOException {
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
            if (buf.size() > 32768) break;
        }
        return buf.toString("UTF-8");
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[Math.max(0, length)];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) break;
            off += n;
        }
        return data;
    }

    private static byte[] readFileBytes(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pipe(in, out);
            return out.toByteArray();
        }
    }

    private static void sendJson(OutputStream out, int code, JSONObject body) throws IOException {
        send(out, code, "application/json", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, int code, String contentType, byte[] body) throws IOException {
        String status;
        switch (code) {
            case 200: status = "OK"; break;
            case 202: status = "Accepted"; break;
            case 204: status = "No Content"; break;
            case 400: status = "Bad Request"; break;
            case 401: status = "Unauthorized"; break;
            case 404: status = "Not Found"; break;
            case 405: status = "Method Not Allowed"; break;
            case 413: status = "Payload Too Large"; break;
            case 500: status = "Internal Server Error"; break;
            case 502: status = "Bad Gateway"; break;
            case 503: status = "Service Unavailable"; break;
            case 504: status = "Gateway Timeout"; break;
            default: status = "Error"; break;
        }
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Authorization, X-Ocean-Token, Content-Type, Mcp-Session-Id, Accept\r\n"
                + "Access-Control-Expose-Headers: Mcp-Session-Id\r\n"
                + "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Ocean MCP Server", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent stop = new Intent(this, OceanMcpHostService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, OceanMcpHostActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 2, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("Ocean MCP Server")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(openPi)
                .addAction(0, "Stop & Revoke", stopPi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }
}
