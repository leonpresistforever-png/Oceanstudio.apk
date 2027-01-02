package studio.ocean.app.rostudio;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Base64;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import io.github.rippelz.rustudio.RustudioActivity;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.mcp.OceanMcpHostService;
import studio.ocean.app.providers.auth.SessionCookieFallback;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.router.SmartRouter;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;

/**
 * Wires OceanStudio to the embedded RoStudio native engine (based on rustudio-org/rustudio v0.11.5, GPL-3.0).
 *
 * Responsibilities:
 *  - Manages a Keystore-sealed bearer token for RoStudio's loopback MCP server (127.0.0.1:44755).
 *  - Writes 0600 mcp.json and assistant_byok.json inside getFilesDir()/config/rustudio/ so RoStudio's
 *    AI Assistant uses Ocean's synced connected model/provider and Ocean's Cloudflare MCP relay URL.
 *  - Optionally syncs Ocean's encrypted Roblox .ROBLOSECURITY cookie into 0600 config/rustudio/roblox-cookie.
 *  - Launches RustudioActivity in its isolated :rostudio process with MCP env vars wired before native startup.
 *  - Provides real JSON-RPC 2.0 MCP client helpers (listTools / callTool) for Ocean chat & agents.
 */
public final class RoStudioBridge {
    public static final int DEFAULT_MCP_PORT = 44755;
    private static final String PREFS = "ocean_rostudio_bridge";
    private static final String KEY_VAULT_MCP_TOKEN = "rostudio_mcp_token";
    private static final String KEY_COOKIE_SYNCED = "roblox_cookie_synced_by_ocean";

    private RoStudioBridge() {}

    @NonNull
    public static String getOrCreateMcpToken(@NonNull Context ctx) {
        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore unavailable; refusing to store RoStudio MCP token unencrypted.");
        }
        String existing = vault.retrieve(KEY_VAULT_MCP_TOKEN);
        if (existing != null && existing.trim().length() >= 16) {
            return existing.trim();
        }
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        String tok = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        vault.store(KEY_VAULT_MCP_TOKEN, tok);
        return tok;
    }

    @NonNull
    public static File configDir(@NonNull Context ctx) {
        File dir = new File(new File(ctx.getFilesDir(), "config"), "rustudio");
        if (!dir.exists()) {
            dir.mkdirs();
            chmod0700(dir);
        }
        return dir;
    }

    @NonNull
    public static File writeSyncedConfigs(@NonNull Context ctx) throws Exception {
        Context app = ctx.getApplicationContext();
        File cfgDir = configDir(app);
        String token = getOrCreateMcpToken(app);

        // 1. Write 0600 mcp.json enabling local MCP + Ocean Cloudflare relay default
        File mcpFile = new File(cfgDir, "mcp.json");
        JSONObject groups = new JSONObject()
                .put("read", true)
                .put("edit", true)
                .put("play", true)
                .put("places", true)
                .put("live", false);
        String relayUrl = OceanMcpHostService.DEFAULT_CLOUDFLARE_RELAY_URL;
        OceanMcpHostService activeHost = OceanMcpHostService.getActive();
        if (activeHost != null && activeHost.getRelayBaseUrl() != null && !activeHost.getRelayBaseUrl().isEmpty()) {
            relayUrl = activeHost.getRelayBaseUrl();
        }
        JSONObject mcp = new JSONObject()
                .put("enabled", true)
                .put("port", DEFAULT_MCP_PORT)
                .put("session_id", activeHost != null ? activeHost.getSessionId() : "")
                .put("relay_url", relayUrl)
                .put("require_token", true)
                .put("token", token)
                .put("groups", groups)
                .put("confirm", "live");
        writePrivateFile(mcpFile, mcp.toString(2));

        // 2. Write 0600 assistant_byok.json synced with Ocean's active connected model/provider
        syncAssistantByokConfig(app, cfgDir, activeHost);

        // 3. Sync encrypted Roblox cookie if connected in Ocean Providers
        syncRobloxSessionCookie(app, cfgDir);

        return mcpFile;
    }

    private static void syncAssistantByokConfig(@NonNull Context app, @NonNull File cfgDir, @Nullable OceanMcpHostService host) {
        try {
            ProviderConnectionStore store = new ProviderConnectionStore(app);
            CredentialVault vault = new CredentialVault(app);
            SharedPreferences routePrefs = app.getSharedPreferences("ocean_agent_route", Context.MODE_PRIVATE);
            String prefProv = routePrefs.getString("preferred_provider_id", "");
            String prefModel = routePrefs.getString("preferred_model", "");

            SmartRouter.RouteDecision dec = new SmartRouter().selectRoute(
                    store.listAll(), false, false, true,
                    prefProv.isEmpty() ? null : prefProv, false);

            JSONObject byok = new JSONObject();
            JSONArray customProviders = new JSONArray();
            String activeProvider = "roblox";
            String activeCustomId = "";

            if (host != null && host.isRunning() && host.getBearerToken() != null && !host.getBearerToken().isEmpty()) {
                String gwModel = (dec != null && dec.selectedModel != null && !dec.selectedModel.isEmpty())
                        ? ((!prefProv.isEmpty() && prefProv.equalsIgnoreCase(dec.connection.providerId) && !prefModel.isEmpty())
                                ? prefModel : dec.selectedModel)
                        : "auto";
                customProviders.put(new JSONObject()
                        .put("id", "ocean-gateway")
                        .put("name", "Ocean Studio Gateway")
                        .put("base_url", "http://127.0.0.1:" + host.getPort() + "/v1")
                        .put("api_key", host.getBearerToken())
                        .put("model", gwModel)
                        .put("api_mode", "chat_completions"));
                activeProvider = "custom";
                activeCustomId = "ocean-gateway";
            }

            String openaiKey = "";
            String openaiModel = "";
            String openaiBase = "https://api.openai.com/v1";
            String anthropicKey = "";
            String anthropicModel = "";
            String geminiKey = "";
            String geminiModel = "";

            for (ProviderConnection c : store.listAll()) {
                if (c.status != ConnectionStatus.CONNECTED || !SmartRouter.isChatCapable(c)) continue;
                if (c.credentialRef == null || c.credentialRef.isEmpty()) continue;
                String secret = vault.retrieve(c.credentialRef);
                if (secret == null || secret.trim().isEmpty()) continue;
                String model = (c.providerId.equalsIgnoreCase(prefProv) && !prefModel.isEmpty())
                        ? prefModel : (c.selectedModel == null ? "" : c.selectedModel);
                String pid = c.providerId.toLowerCase(java.util.Locale.ROOT);
                if ("openai".equals(pid)) {
                    openaiKey = secret.trim();
                    openaiModel = model;
                    if (c.baseUrl != null && !c.baseUrl.isEmpty()) openaiBase = c.baseUrl;
                    if ("roblox".equals(activeProvider)) activeProvider = "openai";
                } else if ("anthropic".equals(pid)) {
                    anthropicKey = secret.trim();
                    anthropicModel = model;
                    if ("roblox".equals(activeProvider)) activeProvider = "anthropic";
                } else if ("google".equals(pid) && secret.trim().startsWith("AIza")) {
                    geminiKey = secret.trim();
                    geminiModel = model;
                    if ("roblox".equals(activeProvider)) activeProvider = "gemini";
                } else if (c.baseUrl != null && !c.baseUrl.trim().isEmpty()) {
                    String cid = "ocean-" + pid.replaceAll("[^a-z0-9_-]", "_");
                    customProviders.put(new JSONObject()
                            .put("id", cid)
                            .put("name", "Ocean · " + c.providerId)
                            .put("base_url", c.baseUrl.trim())
                            .put("api_key", secret.trim())
                            .put("model", model)
                            .put("api_mode", "chat_completions"));
                    if ("roblox".equals(activeProvider)) {
                        activeProvider = "custom";
                        activeCustomId = cid;
                    }
                }
            }

            byok.put("provider", activeProvider)
                    .put("anthropic_api_key", anthropicKey)
                    .put("anthropic_model", anthropicModel)
                    .put("openai_api_key", openaiKey)
                    .put("openai_model", openaiModel)
                    .put("openai_base_url", openaiBase)
                    .put("openai_api_mode", "chat_completions")
                    .put("gemini_api_key", geminiKey)
                    .put("gemini_model", geminiModel)
                    .put("active_custom_provider_id", activeCustomId)
                    .put("custom_providers", customProviders)
                    .put("reasoning_effort", "auto");

            writePrivateFile(new File(cfgDir, "assistant_byok.json"), byok.toString(2));
        } catch (Throwable ignored) {
            // Never block RoStudio launch if optional BYOK sync hits a keystore edge case.
        }
    }

    private static void syncRobloxSessionCookie(@NonNull Context app, @NonNull File cfgDir) {
        try {
            ProviderConnectionStore store = new ProviderConnectionStore(app);
            ProviderConnection roblox = store.findByProviderId("roblox");
            File cookieFile = new File(cfgDir, "roblox-cookie");
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (roblox == null || roblox.status != ConnectionStatus.CONNECTED
                    || roblox.scopes == null || !roblox.scopes.contains("session:cookie")) {
                if (prefs.getBoolean(KEY_COOKIE_SYNCED, false) && cookieFile.exists()) {
                    cookieFile.delete();
                    prefs.edit().putBoolean(KEY_COOKIE_SYNCED, false).apply();
                }
                return;
            }
            String rawCookie = null;
            if (roblox.credentialRef != null && roblox.credentialRef.startsWith("fallback_session_")) {
                rawCookie = SessionCookieFallback.getDecryptedCredential(app, "roblox");
            } else if (roblox.credentialRef != null) {
                rawCookie = new CredentialVault(app).retrieve(roblox.credentialRef);
            }
            String roblosecurity = extractRobloSecurityValue(rawCookie);
            if (roblosecurity != null && !roblosecurity.isEmpty()) {
                writePrivateFile(cookieFile, roblosecurity);
                prefs.edit().putBoolean(KEY_COOKIE_SYNCED, true).apply();
            }
        } catch (Throwable ignored) {
            // Never log raw cookie values.
        }
    }

    @Nullable
    static String extractRobloSecurityValue(@Nullable String header) {
        if (header == null || header.trim().isEmpty()) return null;
        String clean = header.trim();
        if (clean.regionMatches(true, 0, "Cookie:", 0, 7)) {
            clean = clean.substring(7).trim();
        }
        String[] parts = clean.split(";");
        for (String p : parts) {
            String t = p.trim();
            if (t.startsWith(".ROBLOSECURITY=")) {
                String v = t.substring(".ROBLOSECURITY=".length()).trim();
                return v.isEmpty() ? null : v;
            }
        }
        return clean.contains("=") ? null : clean;
    }

    public static void launch(@NonNull Context ctx, @Nullable String openFilePath) {
        try {
            File mcpFile = writeSyncedConfigs(ctx);
            String token = getOrCreateMcpToken(ctx);
            Intent intent = new Intent(ctx, RustudioActivity.class);
            intent.putExtra(RustudioActivity.EXTRA_OCEAN_MCP_PORT, DEFAULT_MCP_PORT);
            intent.putExtra(RustudioActivity.EXTRA_OCEAN_MCP_TOKEN, token);
            intent.putExtra(RustudioActivity.EXTRA_OCEAN_MCP_SETTINGS, mcpFile.getAbsolutePath());
            intent.putExtra(RustudioActivity.EXTRA_OCEAN_NO_UPDATE_CHECK, true);
            if (openFilePath != null && !openFilePath.trim().isEmpty()) {
                intent.putExtra(RustudioActivity.EXTRA_OCEAN_OPEN_PATH, openFilePath.trim());
            }
            if (!(ctx instanceof android.app.Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ctx.startActivity(intent);
        } catch (Throwable t) {
            Toast.makeText(ctx, "Could not launch RoStudio: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @NonNull
    public static JSONObject listTools(@NonNull Context ctx) throws Exception {
        return callMcp(ctx, "tools/list", new JSONObject());
    }

    @NonNull
    public static JSONObject callTool(@NonNull Context ctx, @NonNull String toolName, @Nullable JSONObject args) throws Exception {
        JSONObject params = new JSONObject()
                .put("name", toolName)
                .put("arguments", args == null ? new JSONObject() : args);
        return callMcp(ctx, "tools/call", params);
    }

    @NonNull
    public static JSONObject callMcp(@NonNull Context ctx, @NonNull String method, @NonNull JSONObject params) throws Exception {
        String token = getOrCreateMcpToken(ctx);
        URL url = new URL("http://127.0.0.1:" + DEFAULT_MCP_PORT + "/mcp");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        conn.setRequestMethod("POST");
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(25000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        JSONObject rpc = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", method)
                .put("params", params);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(rpc.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (in != null) {
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) >= 0) buf.write(b, 0, n);
        }
        conn.disconnect();
        String body = buf.toString("UTF-8");
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("RoStudio MCP HTTP " + code + (body.isEmpty() ? " (open RoStudio first to start its local MCP server)" : ": " + body));
        }
        return new JSONObject(body);
    }

    public static boolean isMcpReachable(@NonNull Context ctx) {
        try {
            listTools(ctx);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void writePrivateFile(File file, String content) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
            chmod0700(parent);
        }
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.getFD().sync();
        }
        chmod0600(tmp);
        if (!tmp.renameTo(file)) {
            try (FileOutputStream fos = new FileOutputStream(file, false)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            tmp.delete();
        }
        chmod0600(file);
    }

    private static void chmod0600(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setExecutable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
    }

    private static void chmod0700(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setExecutable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
        f.setExecutable(true, true);
    }
}
