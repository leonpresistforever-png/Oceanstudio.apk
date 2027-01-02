package studio.ocean.app;

import android.content.Context;
import androidx.annotation.NonNull;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.library.OceanLibraryStore;
import studio.ocean.app.mcp.McpClientManager;
import studio.ocean.app.mcp.McpServerConfig;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.auth.SessionCookieFallback;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;
import studio.ocean.app.rostudio.RoStudioBridge;

/**
 * Exposes all connected external provider tools (Roblox with X-CSRF-TOKEN retry, Cloudflare,
 * Vercel, GitHub, custom connections), MCP server tools, Ocean Library asset sync, and
 * RoStudio launch/MCP tools directly to BOTH Main Chat and Playground (Roblox) Chat LLMs.
 */
public final class OceanConnectedToolBridge {
    private static final Map<String, String> csrfCache = new HashMap<>();

    private OceanConnectedToolBridge() {}

    public static boolean handles(@NonNull String name) {
        return "list_connected_tools".equals(name)
                || "call_provider_tool".equals(name)
                || "list_library_assets".equals(name)
                || "open_rostudio".equals(name)
                || "rostudio_mcp".equals(name);
    }

    @NonNull
    public static JSONArray buildExtraToolDeclarations(@NonNull Context ctx, @NonNull McpClientManager mcpClient) {
        JSONArray out = new JSONArray();
        try {
            out.put(tool("list_connected_tools",
                    "List every connected provider (Roblox, Cloudflare, Vercel, GitHub, AI providers, custom), active models, auth modes, and callable provider tool names.",
                    new JSONObject(), new JSONArray()));

            out.put(tool("call_provider_tool",
                    "Invoke a connected provider tool (e.g. Roblox user/assets/places with automatic X-CSRF-TOKEN retry, Cloudflare, Vercel, GitHub, or custom API) using encrypted Keystore credentials.",
                    new JSONObject()
                            .put("provider_id", new JSONObject().put("type", "string").put("description", "Connected provider ID from list_connected_tools (e.g. roblox, cloudflare, vercel, github)."))
                            .put("tool_name", new JSONObject().put("type", "string").put("description", "Exact tool name from list_connected_tools."))
                            .put("params_json", new JSONObject().put("type", "string").put("description", "Optional JSON object string for path placeholder parameters like {userId}."))
                            .put("body_json", new JSONObject().put("type", "string").put("description", "Optional JSON object string for POST/PUT/PATCH body.")),
                    new JSONArray().put("provider_id").put("tool_name")));

            out.put(tool("list_library_assets",
                    "Sync Terminal-created meshes (.obj/.glb/.gltf/.stl), textures (.png/.jpg/.webp), and Luau VFX scripts into Ocean Library and return the asset catalog.",
                    new JSONObject()
                            .put("category", new JSONObject().put("type", "string").put("description", "Optional filter: all, mesh, image, script, audio.")),
                    new JSONArray()));

            out.put(tool("open_rostudio",
                    "Open Ocean's embedded RoStudio (native Roblox-compatible 3D/Luau studio engine) with Ocean MCP and synced AI models wired.",
                    new JSONObject()
                            .put("file_path", new JSONObject().put("type", "string").put("description", "Optional absolute .rbxl/.rbxlx/.rbxm/.rbxmx path to open in RoStudio.")),
                    new JSONArray()));

            out.put(tool("rostudio_mcp",
                    "Call RoStudio's live built-in MCP server (127.0.0.1:44755) to list tools, inspect Explorer, edit scripts/instances, run Luau, playtest, or screenshot.",
                    new JSONObject()
                            .put("action", new JSONObject().put("type", "string").put("description", "One of: status, list_tools, call_tool."))
                            .put("tool_name", new JSONObject().put("type", "string").put("description", "RoStudio MCP tool name when action=call_tool."))
                            .put("arguments_json", new JSONObject().put("type", "string").put("description", "Optional JSON object string of arguments for call_tool.")),
                    new JSONArray().put("action")));

            // Dynamically expose connected external MCP server tools so the LLM can see & invoke them directly.
            for (McpServerConfig server : mcpClient.listServers()) {
                if (!server.isConnected() || server.tools == null) continue;
                for (int i = 0; i < server.tools.length(); i++) {
                    JSONObject t = server.tools.optJSONObject(i);
                    if (t == null) continue;
                    String rawName = t.optString("name", "").trim();
                    if (rawName.isEmpty()) continue;
                    String exposedName = rawName;
                    if (server.disabledTools != null && server.disabledTools.contains(rawName)) continue;
                    JSONObject schema = t.optJSONObject("inputSchema");
                    JSONObject props = schema != null ? schema.optJSONObject("properties") : null;
                    JSONArray req = schema != null ? schema.optJSONArray("required") : null;
                    out.put(tool(exposedName,
                            "[MCP:" + server.name + "] " + t.optString("description", rawName),
                            props == null ? new JSONObject() : new JSONObject(props.toString()),
                            req == null ? new JSONArray() : new JSONArray(req.toString())));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    @NonNull
    public static JSONObject execute(@NonNull Context ctx, @NonNull String name, @NonNull JSONObject args) throws Exception {
        if ("list_connected_tools".equals(name)) {
            return listConnectedTools(ctx);
        }
        if ("call_provider_tool".equals(name)) {
            return callProviderTool(ctx, args);
        }
        if ("list_library_assets".equals(name)) {
            OceanLibraryStore store = new OceanLibraryStore(ctx);
            int synced = store.scanAndSyncWorkspace(ctx);
            String cat = args.optString("category", "all").trim();
            if (cat.isEmpty()) cat = "all";
            List<JSONObject> items = store.list(cat);
            JSONArray arr = new JSONArray();
            for (int i = 0; i < items.size() && i < 60; i++) arr.put(items.get(i));
            return new JSONObject().put("synced_new", synced).put("total", items.size()).put("assets", arr).put("exit_code", 0);
        }
        if ("open_rostudio".equals(name)) {
            String path = args.optString("file_path", "").trim();
            RoStudioBridge.launch(ctx, path.isEmpty() ? null : path);
            return new JSONObject()
                    .put("opened", true)
                    .put("mcp_endpoint", "http://127.0.0.1:" + RoStudioBridge.DEFAULT_MCP_PORT + "/mcp")
                    .put("note", "RoStudio launched with Ocean MCP, synced AI model gateway, and Roblox session config.")
                    .put("exit_code", 0);
        }
        if ("rostudio_mcp".equals(name)) {
            String action = args.optString("action", "status").trim();
            if ("status".equals(action)) {
                boolean up = RoStudioBridge.isMcpReachable(ctx);
                return new JSONObject().put("reachable", up).put("port", RoStudioBridge.DEFAULT_MCP_PORT).put("exit_code", 0);
            }
            if ("list_tools".equals(action)) {
                return RoStudioBridge.listTools(ctx).put("exit_code", 0);
            }
            if ("call_tool".equals(action)) {
                String toolName = args.optString("tool_name", "").trim();
                if (toolName.isEmpty()) throw new IllegalArgumentException("tool_name is required for call_tool");
                String rawArgs = args.optString("arguments_json", "{}").trim();
                JSONObject toolArgs = rawArgs.isEmpty() ? new JSONObject() : new JSONObject(rawArgs);
                return RoStudioBridge.callTool(ctx, toolName, toolArgs).put("exit_code", 0);
            }
            throw new IllegalArgumentException("Unsupported rostudio_mcp action: " + action);
        }
        throw new IllegalArgumentException("Unknown bridge tool: " + name);
    }

    private static JSONObject listConnectedTools(@NonNull Context ctx) throws Exception {
        ProviderConnectionStore store = new ProviderConnectionStore(ctx);
        JSONArray providers = new JSONArray();
        for (ProviderConnection c : store.listAll()) {
            if (c.status != ConnectionStatus.CONNECTED) continue;
            providers.put(new JSONObject()
                    .put("provider_id", c.providerId)
                    .put("account", c.displayAccount == null ? "" : c.displayAccount)
                    .put("strategy", c.strategy == null ? "" : c.strategy.name())
                    .put("model", c.selectedModel == null ? "" : c.selectedModel)
                    .put("scopes", c.scopes == null ? "" : c.scopes));
        }
        JSONArray tools = new JSONArray();
        for (ProviderTemplateRegistry.ConnectedTool ct : ProviderTemplateRegistry.listConnectedTools(ctx)) {
            tools.put(new JSONObject()
                    .put("provider_id", ct.providerId)
                    .put("provider_name", ct.providerName)
                    .put("tool_name", ct.spec.name)
                    .put("method", ct.spec.method)
                    .put("path", ct.spec.path)
                    .put("description", ct.spec.description));
        }
        return new JSONObject()
                .put("connected_providers", providers)
                .put("provider_tools", tools)
                .put("rostudio_mcp_reachable", RoStudioBridge.isMcpReachable(ctx))
                .put("exit_code", 0);
    }

    private static JSONObject callProviderTool(@NonNull Context ctx, @NonNull JSONObject args) throws Exception {
        String pid = args.optString("provider_id", "").trim();
        String toolName = args.optString("tool_name", "").trim();
        ProviderTemplateRegistry.ConnectedTool match = null;
        for (ProviderTemplateRegistry.ConnectedTool ct : ProviderTemplateRegistry.listConnectedTools(ctx)) {
            if (ct.providerId.equalsIgnoreCase(pid) && ct.spec.name.equalsIgnoreCase(toolName)) {
                match = ct;
                break;
            }
        }
        if (match == null) {
            throw new IOException("No connected provider tool found for " + pid + "/" + toolName + ". Call list_connected_tools first.");
        }
        ProviderConnection connObj = new ProviderConnectionStore(ctx).findByProviderId(match.providerId);
        if (connObj == null || connObj.status != ConnectionStatus.CONNECTED) {
            throw new IOException("Provider not connected: " + match.providerId);
        }
        String resolvedPath = match.spec.path;
        String paramsJson = args.optString("params_json", "").trim();
        if (!paramsJson.isEmpty()) {
            JSONObject pObj = new JSONObject(paramsJson);
            Iterator<String> keys = pObj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String ph = "{" + k + "}";
                if (resolvedPath.contains(ph)) {
                    resolvedPath = resolvedPath.replace(ph, URLEncoder.encode(pObj.optString(k, ""), "UTF-8"));
                }
            }
        }
        String base = match.baseUrl == null ? "" : match.baseUrl.trim();
        String cleanBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String target = resolvedPath.startsWith("http") ? resolvedPath : (cleanBase + resolvedPath);
        boolean isLoopback = target.startsWith("http://127.0.0.1:") || target.startsWith("http://localhost:");
        if (!target.startsWith("https://") && !isLoopback) {
            throw new IOException("Blocked non-HTTPS upstream URL");
        }
        String bodyRaw = args.optString("body_json", "").trim();
        byte[] payload = !bodyRaw.isEmpty() ? bodyRaw.getBytes(StandardCharsets.UTF_8) : null;
        boolean mutating = "POST".equalsIgnoreCase(match.spec.method) || "PUT".equalsIgnoreCase(match.spec.method)
                || "PATCH".equalsIgnoreCase(match.spec.method) || "DELETE".equalsIgnoreCase(match.spec.method);
        boolean isCookie = connObj.scopes != null && connObj.scopes.contains("session:cookie");
        int code = 0;
        String responseText = "";
        int maxAttempts = (match.supportsCsrf && mutating) ? 2 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            HttpURLConnection http = (HttpURLConnection) (isLoopback
                    ? new URL(target).openConnection(Proxy.NO_PROXY)
                    : new URL(target).openConnection());
            http.setRequestMethod(match.spec.method);
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(10000);
            http.setReadTimeout(20000);
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("User-Agent", "OceanStudio-Agent/1.4");
            if (match.supportsCsrf) {
                String cached;
                synchronized (csrfCache) { cached = csrfCache.get(match.providerId); }
                if (cached != null && !cached.isEmpty()) http.setRequestProperty("X-CSRF-TOKEN", cached);
            }
            boolean authed;
            if (connObj.credentialRef != null && connObj.credentialRef.startsWith("fallback_session_")) {
                authed = SessionCookieFallback.applyAuthHeader(ctx, connObj.providerId, http,
                        isCookie ? ProviderTemplateRegistry.VERIFY_COOKIE_SESSION : ProviderTemplateRegistry.VERIFY_BEARER_API);
            } else {
                String secret = new CredentialVault(ctx).retrieve(connObj.credentialRef);
                if (secret != null && !secret.isEmpty()) {
                    if (isCookie) http.setRequestProperty("Cookie", secret);
                    else if ("Authorization".equalsIgnoreCase(match.apiKeyHeader)) {
                        http.setRequestProperty("Authorization", secret.startsWith("Bearer ") ? secret : "Bearer " + secret);
                    } else {
                        http.setRequestProperty(match.apiKeyHeader, secret);
                    }
                    authed = true;
                } else {
                    authed = false;
                }
            }
            if (!authed) {
                http.disconnect();
                throw new IOException("Credentials unavailable in Android Keystore for " + match.providerName);
            }
            if (payload != null && mutating) {
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = http.getOutputStream()) { os.write(payload); }
            }
            code = http.getResponseCode();
            String newCsrf = http.getHeaderField("x-csrf-token");
            if (match.supportsCsrf && newCsrf != null && !newCsrf.trim().isEmpty()) {
                synchronized (csrfCache) { csrfCache.put(match.providerId, newCsrf.trim()); }
            }
            if (code == 403 && match.supportsCsrf && mutating && newCsrf != null && !newCsrf.trim().isEmpty() && attempt + 1 < maxAttempts) {
                http.disconnect();
                continue;
            }
            InputStream in = code >= 200 && code < 400 ? http.getInputStream() : http.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) >= 0 && buf.size() < 65536) buf.write(b, 0, n);
            }
            http.disconnect();
            responseText = buf.toString("UTF-8");
            break;
        }
        return new JSONObject()
                .put("provider", match.providerName)
                .put("tool", match.spec.name)
                .put("http_status", code)
                .put("response", responseText)
                .put("exit_code", (code >= 200 && code < 400) ? 0 : code);
    }

    private static JSONObject tool(String name, String description, JSONObject properties, JSONArray required) throws Exception {
        JSONObject params = new JSONObject().put("type", "object").put("properties", properties);
        if (required != null && required.length() > 0) params.put("required", required);
        return new JSONObject().put("name", name).put("description", description).put("parameters", params);
    }
}
