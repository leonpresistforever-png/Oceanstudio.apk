package studio.ocean.app.providers;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.model.ProviderDescriptor;
import studio.ocean.app.providers.state.ProviderConnectionStore;

/**
 * Registry of pre-built service login/API/MCP templates and user-created custom connections.
 *
 * Strictly separates:
 *  - apiBaseUrl (Bearer / OAuth / Open Cloud API key endpoints)
 *  - cookieApiBaseUrl (same-origin web session endpoints verified against real identity payloads)
 *  - mcpEndpoint (official RFC 9728 OAuth 2.1 remote MCP servers)
 *  - Tool authScope ("cookie_only" | "bearer_only" | "both") so cookie sessions never blindly hit
 *    Bearer-only APIs and fail with 401.
 *  - X-CSRF-TOKEN 403-challenge-retry flags (e.g. Roblox .ROBLOSECURITY pattern).
 */
public final class ProviderTemplateRegistry {
    public static final String AUTH_OAUTH_PKCE = "oauth_pkce";
    public static final String AUTH_DEVICE_FLOW = "device_flow";
    public static final String AUTH_WEBVIEW_COOKIE = "webview_cookie";
    public static final String AUTH_API_KEY = "api_key";

    public static final String VERIFY_COOKIE_SESSION = "cookie_session";
    public static final String VERIFY_BEARER_API = "bearer_api";

    public static final String SCOPE_COOKIE_ONLY = "cookie_only";
    public static final String SCOPE_BEARER_ONLY = "bearer_only";
    public static final String SCOPE_BOTH = "both";

    private static final String PREF_CUSTOM = "ocean_custom_templates";
    private static final String KEY_TEMPLATES = "templates_json";

    private static final String[] AUTH_PATH_MARKERS = {
            "/login", "/signin", "/sign-in", "/sign_in", "/auth", "/oauth",
            "/session", "/sessions", "/signup", "/sign-up", "/two-factor",
            "/2fa", "/challenge", "/checkpoint", "/sso", "/forgot", "/password",
            "/verify", "/consent", "/servicelogin", "/accountchooser"
    };

    public static final class ToolSpec {
        public final String name;
        public final String description;
        public final String method;
        public final String path;
        public final String authScope;

        public ToolSpec(@NonNull String name, @NonNull String description,
                        @NonNull String method, @NonNull String path) {
            this(name, description, method, path, SCOPE_BOTH);
        }

        public ToolSpec(@NonNull String name, @NonNull String description,
                        @NonNull String method, @NonNull String path,
                        @NonNull String authScope) {
            this.name = name;
            this.description = description;
            this.method = method.toUpperCase(Locale.ROOT);
            this.path = path;
            this.authScope = authScope;
        }

        public boolean allows(boolean isCookieSession) {
            if (SCOPE_BOTH.equals(authScope)) return true;
            return isCookieSession ? SCOPE_COOKIE_ONLY.equals(authScope) : SCOPE_BEARER_ONLY.equals(authScope);
        }

        public JSONObject toJson() throws Exception {
            return new JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("method", method)
                    .put("path", path)
                    .put("auth_scope", authScope);
        }

        public static ToolSpec fromJson(JSONObject o) {
            if (o == null) return null;
            String n = o.optString("name", "").trim();
            if (n.isEmpty()) return null;
            return new ToolSpec(
                    n,
                    o.optString("description", "Connected provider operation"),
                    o.optString("method", "GET"),
                    o.optString("path", "/"),
                    o.optString("auth_scope", SCOPE_BOTH)
            );
        }
    }

    public static final class ConnectedTool {
        public final String providerId;
        public final String providerName;
        public final String baseUrl;
        public final String verifyMethod;
        public final boolean supportsCsrf;
        public final String apiKeyHeader;
        public final ToolSpec spec;

        public ConnectedTool(String providerId, String providerName, String baseUrl,
                             String verifyMethod, boolean supportsCsrf,
                             String apiKeyHeader, ToolSpec spec) {
            this.providerId = providerId;
            this.providerName = providerName;
            this.baseUrl = baseUrl;
            this.verifyMethod = verifyMethod;
            this.supportsCsrf = supportsCsrf;
            this.apiKeyHeader = (apiKeyHeader == null || apiKeyHeader.isEmpty()) ? "Authorization" : apiKeyHeader;
            this.spec = spec;
        }
    }

    public static final class Template {
        public final String id;
        public final String name;
        public final String authMode;
        public final String loginUrl;
        public final String successUrlPattern;
        public final String verifyUrlCookie;
        public final String verifyUrlBearer;
        public final String verifyMethod;
        public final String verifyJsonKey;
        public final String verifyHtmlMarker;
        public final String apiBaseUrl;
        public final String cookieApiBaseUrl;
        public final String mcpEndpoint;
        public final boolean supportsCsrf;
        public final String apiKeyHeader;
        public final String authNote;
        public final List<ToolSpec> toolsManifest;
        public final boolean isCustom;

        public Template(@NonNull String id,
                        @NonNull String name,
                        @NonNull String authMode,
                        @Nullable String loginUrl,
                        @Nullable String successUrlPattern,
                        @Nullable String verifyUrlCookie,
                        @Nullable String verifyUrlBearer,
                        @NonNull String verifyMethod,
                        @Nullable String verifyJsonKey,
                        @Nullable String verifyHtmlMarker,
                        @Nullable String apiBaseUrl,
                        @Nullable String cookieApiBaseUrl,
                        @Nullable String mcpEndpoint,
                        boolean supportsCsrf,
                        @Nullable String apiKeyHeader,
                        @Nullable String authNote,
                        @Nullable List<ToolSpec> toolsManifest,
                        boolean isCustom) {
            this.id = safeId(id);
            this.name = name.trim();
            this.authMode = authMode;
            this.loginUrl = nonNull(loginUrl);
            this.successUrlPattern = nonNull(successUrlPattern);
            this.verifyUrlCookie = nonNull(verifyUrlCookie);
            this.verifyUrlBearer = nonNull(verifyUrlBearer);
            this.verifyMethod = VERIFY_COOKIE_SESSION.equals(verifyMethod) ? VERIFY_COOKIE_SESSION : VERIFY_BEARER_API;
            this.verifyJsonKey = nonNull(verifyJsonKey);
            this.verifyHtmlMarker = nonNull(verifyHtmlMarker);
            this.apiBaseUrl = nonNull(apiBaseUrl);
            this.cookieApiBaseUrl = nonNull(cookieApiBaseUrl);
            this.mcpEndpoint = nonNull(mcpEndpoint);
            this.supportsCsrf = supportsCsrf;
            this.apiKeyHeader = nonNull(apiKeyHeader).isEmpty() ? "Authorization" : nonNull(apiKeyHeader);
            this.authNote = nonNull(authNote);
            this.toolsManifest = toolsManifest != null
                    ? Collections.unmodifiableList(new ArrayList<>(toolsManifest))
                    : Collections.emptyList();
            this.isCustom = isCustom;
        }

        public String preferredVerifyUrl(String method) {
            if (VERIFY_COOKIE_SESSION.equals(method)) {
                return verifyUrlCookie;
            }
            if (!verifyUrlBearer.isEmpty()) return verifyUrlBearer;
            if (!apiBaseUrl.isEmpty()) return stripTrailingSlash(apiBaseUrl) + "/models";
            return "";
        }

        public String baseUrlFor(boolean isCookieSession) {
            if (isCookieSession && !cookieApiBaseUrl.isEmpty()) return cookieApiBaseUrl;
            return !apiBaseUrl.isEmpty() ? apiBaseUrl : cookieApiBaseUrl;
        }

        public String authModeLabel() {
            if (AUTH_WEBVIEW_COOKIE.equals(authMode)) return "WebView Session Cookie";
            if (AUTH_DEVICE_FLOW.equals(authMode)) return "RFC 8628 Device Flow";
            if (AUTH_OAUTH_PKCE.equals(authMode)) return "OAuth 2.0 PKCE";
            return "Bearer / API Key";
        }

        public JSONObject toJson() throws Exception {
            JSONArray tools = new JSONArray();
            for (ToolSpec t : toolsManifest) tools.put(t.toJson());
            return new JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("auth_mode", authMode)
                    .put("login_url", loginUrl)
                    .put("success_url_pattern", successUrlPattern)
                    .put("verify_url_cookie", verifyUrlCookie)
                    .put("verify_url_bearer", verifyUrlBearer)
                    .put("verify_method", verifyMethod)
                    .put("verify_json_key", verifyJsonKey)
                    .put("verify_html_marker", verifyHtmlMarker)
                    .put("api_base_url", apiBaseUrl)
                    .put("cookie_api_base_url", cookieApiBaseUrl)
                    .put("mcp_endpoint", mcpEndpoint)
                    .put("supports_csrf", supportsCsrf)
                    .put("api_key_header", apiKeyHeader)
                    .put("auth_note", authNote)
                    .put("tools_manifest", tools)
                    .put("is_custom", isCustom);
        }

        public static Template fromJson(JSONObject o) {
            if (o == null) return null;
            String id = o.optString("id", "").trim();
            String name = o.optString("name", "").trim();
            if (id.isEmpty() || name.isEmpty()) return null;
            List<ToolSpec> tools = new ArrayList<>();
            JSONArray arr = o.optJSONArray("tools_manifest");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    ToolSpec spec = ToolSpec.fromJson(arr.optJSONObject(i));
                    if (spec != null) tools.add(spec);
                }
            }
            return new Template(
                    id, name,
                    o.optString("auth_mode", AUTH_WEBVIEW_COOKIE),
                    o.optString("login_url", ""),
                    o.optString("success_url_pattern", ""),
                    o.optString("verify_url_cookie", ""),
                    o.optString("verify_url_bearer", ""),
                    o.optString("verify_method", VERIFY_COOKIE_SESSION),
                    o.optString("verify_json_key", ""),
                    o.optString("verify_html_marker", ""),
                    o.optString("api_base_url", ""),
                    o.optString("cookie_api_base_url", ""),
                    o.optString("mcp_endpoint", ""),
                    o.optBoolean("supports_csrf", false),
                    o.optString("api_key_header", "Authorization"),
                    o.optString("auth_note", ""),
                    tools,
                    o.optBoolean("is_custom", true)
            );
        }
    }

    private static final Map<String, Template> BUILTINS = buildBuiltins();

    private ProviderTemplateRegistry() {}

    public static List<Template> builtins() {
        return new ArrayList<>(BUILTINS.values());
    }

    public static List<Template> loadCustom(@Nullable Context context) {
        if (context == null) return Collections.emptyList();
        List<Template> out = new ArrayList<>();
        try {
            SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREF_CUSTOM, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_TEMPLATES, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                Template t = Template.fromJson(arr.optJSONObject(i));
                if (t != null) out.add(t);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void saveCustom(@NonNull Context context, @NonNull Template template) {
        try {
            List<Template> existing = loadCustom(context);
            JSONArray arr = new JSONArray();
            boolean replaced = false;
            for (Template t : existing) {
                if (t.id.equals(template.id)) {
                    arr.put(template.toJson());
                    replaced = true;
                } else {
                    arr.put(t.toJson());
                }
            }
            if (!replaced) arr.put(template.toJson());
            context.getApplicationContext().getSharedPreferences(PREF_CUSTOM, Context.MODE_PRIVATE)
                    .edit().putString(KEY_TEMPLATES, arr.toString()).apply();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to save custom connection template: " + e.getMessage(), e);
        }
    }

    public static void deleteCustom(@NonNull Context context, @NonNull String id) {
        String cleanId = safeId(id);
        try {
            List<Template> existing = loadCustom(context);
            JSONArray arr = new JSONArray();
            for (Template t : existing) {
                if (!t.id.equals(cleanId)) arr.put(t.toJson());
            }
            context.getApplicationContext().getSharedPreferences(PREF_CUSTOM, Context.MODE_PRIVATE)
                    .edit().putString(KEY_TEMPLATES, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    public static List<Template> all(@Nullable Context context) {
        LinkedHashMap<String, Template> map = new LinkedHashMap<>(BUILTINS);
        for (Template custom : loadCustom(context)) map.put(custom.id, custom);
        return new ArrayList<>(map.values());
    }

    @Nullable
    public static Template find(@Nullable Context context, @Nullable String id) {
        if (id == null || id.trim().isEmpty()) return null;
        String clean = safeId(id);
        for (Template custom : loadCustom(context)) {
            if (custom.id.equals(clean)) return custom;
        }
        Template built = BUILTINS.get(clean);
        if (built != null) return built;
        for (Template t : BUILTINS.values()) {
            if (clean.contains(t.id)) return t;
        }
        return null;
    }

    public static Template createCustom(@NonNull String name,
                                        @Nullable String loginUrl,
                                        @Nullable String apiBaseUrl,
                                        @Nullable String verifyUrl,
                                        @NonNull String authMode) {
        String id = "custom_" + safeId(name);
        String cleanLogin = nonNull(loginUrl);
        String cleanApi = nonNull(apiBaseUrl);
        String cleanVerify = nonNull(verifyUrl);
        String verifyMethod = AUTH_WEBVIEW_COOKIE.equals(authMode) ? VERIFY_COOKIE_SESSION : VERIFY_BEARER_API;

        if (cleanVerify.isEmpty()) {
            if (AUTH_WEBVIEW_COOKIE.equals(authMode)) {
                cleanVerify = !cleanLogin.isEmpty() ? cleanLogin : cleanApi;
            } else if (!cleanApi.isEmpty()) {
                String base = stripTrailingSlash(cleanApi);
                cleanVerify = base.endsWith("/models") ? base : (base.endsWith("/v1") ? base + "/models" : base);
            } else {
                cleanVerify = cleanLogin;
            }
        }

        String successPattern = !cleanLogin.isEmpty() ? hostOf(cleanLogin) : "";
        List<ToolSpec> tools = new ArrayList<>();
        if (!cleanApi.isEmpty()) {
            String scope = AUTH_WEBVIEW_COOKIE.equals(authMode) ? SCOPE_COOKIE_ONLY : SCOPE_BEARER_ONLY;
            if (cleanApi.contains("/v1")) {
                tools.add(new ToolSpec(id + "_list_models", "List available models from " + name, "GET", "/models", scope));
                tools.add(new ToolSpec(id + "_chat_completions", "Send chat completion via " + name, "POST", "/chat/completions", scope));
            } else {
                tools.add(new ToolSpec(id + "_api_get", "GET authenticated resource from " + name, "GET", "", scope));
            }
        } else {
            tools.add(new ToolSpec(id + "_session_check", "Verify active session for " + name, "GET", "", SCOPE_COOKIE_ONLY));
        }

        String verifyCookie = AUTH_WEBVIEW_COOKIE.equals(authMode) ? cleanVerify : "";
        String verifyBearer = AUTH_WEBVIEW_COOKIE.equals(authMode) ? "" : cleanVerify;

        return new Template(id, name, authMode, cleanLogin, successPattern,
                verifyCookie, verifyBearer, verifyMethod, "", "",
                cleanApi, AUTH_WEBVIEW_COOKIE.equals(authMode) ? cleanApi : "",
                "", false, "Authorization", "User-defined custom connection", tools, true);
    }

    public static boolean matchesSuccessUrl(@Nullable String loginUrl,
                                            @Nullable String successUrlPattern,
                                            @Nullable String verifyUrlCookie,
                                            @Nullable String currentUrl) {
        if (currentUrl == null || currentUrl.trim().isEmpty()) return false;
        String cur = currentUrl.trim();
        String curLower = cur.toLowerCase(Locale.ROOT);
        if (!curLower.startsWith("https://") && !curLower.startsWith("http://127.0.0.1:")
                && !curLower.startsWith("http://localhost:")) {
            return false;
        }
        URI curUri;
        try { curUri = URI.create(cur); } catch (Exception e) { return false; }
        String curHost = curUri.getHost() == null ? "" : curUri.getHost().toLowerCase(Locale.ROOT);
        String curPath = curUri.getPath() == null ? "/" : curUri.getPath().toLowerCase(Locale.ROOT);
        if (curHost.isEmpty() || isAuthPath(curPath)) return false;

        if (verifyUrlCookie != null && !verifyUrlCookie.trim().isEmpty()) {
            try {
                URI vUri = URI.create(verifyUrlCookie.trim());
                String vHost = vUri.getHost() == null ? "" : vUri.getHost().toLowerCase(Locale.ROOT);
                String vPath = vUri.getPath() == null || vUri.getPath().isEmpty() ? "/" : vUri.getPath().toLowerCase(Locale.ROOT);
                if (curHost.equals(vHost) && (curPath.equals(vPath) || (!"/".equals(vPath) && curPath.startsWith(vPath)))) {
                    return true;
                }
            } catch (Exception ignored) {}
        }

        if (successUrlPattern != null && !successUrlPattern.trim().isEmpty()) {
            String pat = successUrlPattern.trim();
            if (pat.startsWith("^")) {
                try { return cur.matches(pat); } catch (Exception ignored) {}
            } else {
                String patLower = pat.toLowerCase(Locale.ROOT);
                if (curHost.equals(patLower) || curHost.endsWith("." + patLower) || curLower.startsWith(patLower)) {
                    return true;
                }
            }
        }

        if (loginUrl != null && !loginUrl.trim().isEmpty()) {
            String loginHost = hostOf(loginUrl);
            return !loginHost.isEmpty() && (curHost.equals(loginHost) || curHost.endsWith("." + loginHost));
        }
        return false;
    }

    public static boolean isAuthPath(@Nullable String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        for (String m : AUTH_PATH_MARKERS) {
            if (lower.equals(m) || lower.startsWith(m + "/") || lower.contains(m + "/") || lower.endsWith(m)) {
                return true;
            }
        }
        return false;
    }

    /** Returns ONLY tools actually compatible with the active connection's authentication type. */
    public static List<ConnectedTool> listConnectedTools(@NonNull Context context) {
        List<ConnectedTool> out = new ArrayList<>();
        ProviderConnectionStore store = new ProviderConnectionStore(context);
        for (ProviderConnection conn : store.listAll()) {
            if (conn.status != ConnectionStatus.CONNECTED) continue;
            Template t = find(context, conn.providerId);
            String provName = t != null ? t.name : conn.providerId;
            boolean isCookie = conn.scopes != null && conn.scopes.contains("session:cookie");
            String method = isCookie ? VERIFY_COOKIE_SESSION : VERIFY_BEARER_API;
            String baseUrl = (t != null) ? t.baseUrlFor(isCookie) : (conn.baseUrl == null ? "" : conn.baseUrl);
            if ((baseUrl == null || baseUrl.isEmpty()) && conn.baseUrl != null) baseUrl = conn.baseUrl;
            boolean csrf = t != null && t.supportsCsrf;
            String keyHdr = t != null ? t.apiKeyHeader : "Authorization";
            if (t != null && !t.toolsManifest.isEmpty()) {
                for (ToolSpec spec : t.toolsManifest) {
                    if (spec.allows(isCookie)) {
                        out.add(new ConnectedTool(conn.providerId, provName, baseUrl, method, csrf, keyHdr, spec));
                    }
                }
            } else if (!isCookie) {
                String cleanId = safeId(conn.providerId);
                out.add(new ConnectedTool(conn.providerId, provName, baseUrl, method, false, "Authorization",
                        new ToolSpec(cleanId + "_list_models", "List models on " + provName, "GET", "/models", SCOPE_BEARER_ONLY)));
            }
        }
        return out;
    }

    public static ProviderDescriptor descriptorForCustom(@NonNull Template t, int iconRes) {
        return new ProviderDescriptor(
                t.id, t.name,
                t.authModeLabel() + (t.apiBaseUrl.isEmpty() ? "" : " · " + t.apiBaseUrl),
                t.apiBaseUrl.isEmpty() ? t.loginUrl : t.apiBaseUrl,
                "custom",
                Collections.singletonList(
                        AUTH_API_KEY.equals(t.authMode)
                                ? studio.ocean.app.providers.model.AuthStrategy.API_KEY
                                : studio.ocean.app.providers.model.AuthStrategy.CUSTOM_ENDPOINT),
                "API key, Bearer token, or WebView session cookie",
                iconRes, false, null
        );
    }

    public static String safeId(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return "custom";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
    }

    private static String hostOf(String url) {
        try {
            String h = URI.create(url.trim()).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    private static String stripTrailingSlash(String s) {
        if (s == null) return "";
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }

    private static Map<String, Template> buildBuiltins() {
        LinkedHashMap<String, Template> m = new LinkedHashMap<>();

        m.put("cloudflare", new Template(
                "cloudflare", "Cloudflare", AUTH_OAUTH_PKCE,
                "https://dash.cloudflare.com/login", "dash.cloudflare.com",
                "https://dash.cloudflare.com/api/v4/user",
                "https://api.cloudflare.com/client/v4/user/tokens/verify",
                VERIFY_COOKIE_SESSION, "result", "",
                "https://api.cloudflare.com/client/v4",
                "https://dash.cloudflare.com/api/v4",
                "https://mcp.cloudflare.com/mcp",
                false, "Authorization",
                "Dashboard cookies call dash.cloudflare.com/api/v4; API Tokens call api.cloudflare.com/client/v4; Official MCP uses OAuth 2.1.",
                Arrays.asList(
                        new ToolSpec("cloudflare_verify_token", "Verify Cloudflare API token status", "GET", "/user/tokens/verify", SCOPE_BEARER_ONLY),
                        new ToolSpec("cloudflare_user_info", "Read Cloudflare user metadata", "GET", "/user", SCOPE_BOTH),
                        new ToolSpec("cloudflare_list_accounts", "List accessible Cloudflare accounts", "GET", "/accounts", SCOPE_BOTH),
                        new ToolSpec("cloudflare_list_zones", "List Cloudflare DNS zones", "GET", "/zones", SCOPE_BOTH),
                        new ToolSpec("cloudflare_list_workers", "List Workers scripts for an account", "GET", "/accounts/{account_id}/workers/scripts", SCOPE_BOTH)
                ),
                false
        ));

        m.put("vercel", new Template(
                "vercel", "Vercel", AUTH_API_KEY,
                "https://vercel.com/login", "vercel.com",
                "https://vercel.com/api/v2/user",
                "https://api.vercel.com/v2/user",
                VERIFY_COOKIE_SESSION, "user", "",
                "https://api.vercel.com",
                "https://vercel.com/api",
                "https://mcp.vercel.com",
                false, "Authorization",
                "Web cookies call vercel.com/api/v2; Access Tokens call api.vercel.com; Official Vercel MCP uses RFC 9728 OAuth 2.1.",
                Arrays.asList(
                        new ToolSpec("vercel_get_user", "Fetch authenticated Vercel user profile", "GET", "/v2/user", SCOPE_BOTH),
                        new ToolSpec("vercel_list_projects", "List Vercel projects", "GET", "/v9/projects", SCOPE_BOTH),
                        new ToolSpec("vercel_list_deployments", "List recent Vercel deployments", "GET", "/v6/deployments?limit=20", SCOPE_BOTH),
                        new ToolSpec("vercel_list_teams", "List Vercel teams", "GET", "/v2/teams", SCOPE_BOTH)
                ),
                false
        ));

        m.put("roblox", new Template(
                "roblox", "Roblox (Cookie + CSRF / Open Cloud)", AUTH_WEBVIEW_COOKIE,
                "https://www.roblox.com/login", "www.roblox.com",
                "https://users.roblox.com/v1/users/authenticated",
                "https://apis.roblox.com/cloud/v2/universes",
                VERIFY_COOKIE_SESSION, "id", "",
                "https://apis.roblox.com",
                "https://users.roblox.com",
                "",
                true, "x-api-key",
                "RoStudio pattern: WebView captures .ROBLOSECURITY cookie, verifies JSON identity at users.roblox.com, and retries 403 POSTs with X-CSRF-TOKEN. Prefer Open Cloud x-api-key for uploads.",
                Arrays.asList(
                        new ToolSpec("roblox_authenticated_user", "Fetch signed-in Roblox account identity (id/name)", "GET", "/v1/users/authenticated", SCOPE_COOKIE_ONLY),
                        new ToolSpec("roblox_user_presence", "Query Roblox user online presence (uses X-CSRF-TOKEN retry)", "POST", "https://presence.roblox.com/v1/presence/users", SCOPE_COOKIE_ONLY),
                        new ToolSpec("roblox_cloud_universes", "List Roblox Open Cloud universes (requires Open Cloud x-api-key)", "GET", "/cloud/v2/universes", SCOPE_BEARER_ONLY)
                ),
                false
        ));

        m.put("github", new Template(
                "github", "GitHub", AUTH_DEVICE_FLOW,
                "https://github.com/login", "github.com",
                "https://github.com/settings/profile",
                "https://api.github.com/user",
                VERIFY_BEARER_API, "login", "user-login",
                "https://api.github.com",
                "https://github.com",
                "",
                false, "Authorization",
                "Note: api.github.com rejects browser cookies — REST API tools require a PAT or OAuth Device Flow. Web cookies verify github.com/settings/profile only.",
                Arrays.asList(
                        new ToolSpec("github_web_profile", "Fetch signed-in GitHub web profile HTML", "GET", "/settings/profile", SCOPE_COOKIE_ONLY),
                        new ToolSpec("github_user_profile", "Fetch authenticated GitHub REST user profile", "GET", "/user", SCOPE_BEARER_ONLY),
                        new ToolSpec("github_list_repos", "List repositories for authenticated user", "GET", "/user/repos?per_page=30&sort=updated", SCOPE_BEARER_ONLY),
                        new ToolSpec("github_get_repo", "Inspect a GitHub repository", "GET", "/repos/{owner}/{repo}", SCOPE_BEARER_ONLY),
                        new ToolSpec("github_search_repos", "Search GitHub repositories", "GET", "/search/repositories?q={query}", SCOPE_BEARER_ONLY),
                        new ToolSpec("github_list_issues", "List open issues in a repository", "GET", "/repos/{owner}/{repo}/issues", SCOPE_BEARER_ONLY)
                ),
                false
        ));

        m.put("openai", new Template(
                "openai", "OpenAI", AUTH_OAUTH_PKCE,
                "https://chatgpt.com/auth/login", "chatgpt.com",
                "https://chatgpt.com/api/auth/session",
                "https://api.openai.com/v1/models",
                VERIFY_BEARER_API, "user", "",
                "https://api.openai.com/v1",
                "https://chatgpt.com",
                "",
                false, "Authorization",
                "api.openai.com/v1 requires OAuth (SIWC) or an API key. ChatGPT web cookies only verify chatgpt.com/api/auth/session (non-empty user required).",
                Arrays.asList(
                        new ToolSpec("openai_web_session", "Check ChatGPT web session status", "GET", "/api/auth/session", SCOPE_COOKIE_ONLY),
                        new ToolSpec("openai_list_models", "List available OpenAI API models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("openai_chat_completions", "Run OpenAI chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ),
                false
        ));

        m.put("anthropic", new Template(
                "anthropic", "Anthropic", AUTH_API_KEY,
                "", "", "",
                "https://api.anthropic.com/v1/models",
                VERIFY_BEARER_API, "data", "",
                "https://api.anthropic.com/v1", "", "",
                false, "x-api-key",
                "Use an Anthropic API key (console.anthropic.com) or Claude Code CLI bridge.",
                Arrays.asList(
                        new ToolSpec("anthropic_list_models", "List available Anthropic models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("anthropic_messages", "Call Anthropic messages API", "POST", "/messages", SCOPE_BEARER_ONLY)
                ),
                false
        ));

        m.put("google", new Template(
                "google", "Google Gemini", AUTH_API_KEY,
                "", "", "",
                "https://generativelanguage.googleapis.com/v1beta/models",
                VERIFY_BEARER_API, "models", "",
                "https://generativelanguage.googleapis.com", "", "",
                false, "x-goog-api-key",
                "Google browser cookies do not authorize the Gemini REST API. Use an API key from aistudio.google.com.",
                Arrays.asList(new ToolSpec("google_list_models", "List Gemini models", "GET", "/v1beta/models", SCOPE_BEARER_ONLY)),
                false
        ));

        // Honest Antigravity entries: NEVER probe marketing page https://antigravity.google/ as cookie auth!
        String agNote = "Antigravity has no public third-party OAuth endpoint or browser-cookie API. Use the official agy CLI bridge, Ocean Gateway, or a Gemini API key.";
        m.put("antigravity", new Template("antigravity", "Google Antigravity CLI", AUTH_OAUTH_PKCE, "", "", "", "", VERIFY_BEARER_API, "", "", "https://generativelanguage.googleapis.com", "", "", false, "x-goog-api-key", agNote, Collections.emptyList(), false));
        m.put("antigravity_ide", new Template("antigravity_ide", "Google Antigravity IDE", AUTH_OAUTH_PKCE, "", "", "", "", VERIFY_BEARER_API, "", "", "", "", "", false, "Authorization", agNote, Collections.emptyList(), false));
        m.put("antigravity_20", new Template("antigravity_20", "Google Antigravity Models", AUTH_OAUTH_PKCE, "", "", "", "", VERIFY_BEARER_API, "", "", "https://generativelanguage.googleapis.com", "", "", false, "x-goog-api-key", agNote, Collections.emptyList(), false));

        m.put("kimi", new Template("kimi", "Kimi Code", AUTH_DEVICE_FLOW, "", "", "", "https://api.moonshot.cn/v1/models", VERIFY_BEARER_API, "data", "", "https://api.moonshot.cn/v1", "", "", false, "Authorization", "Use Kimi CLI login or Moonshot API key.",
                Arrays.asList(
                        new ToolSpec("kimi_list_models", "List Moonshot Kimi models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("kimi_chat_completions", "Run Kimi chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("openrouter", new Template("openrouter", "OpenRouter", AUTH_API_KEY, "", "", "", "https://openrouter.ai/api/v1/auth/key", VERIFY_BEARER_API, "data", "", "https://openrouter.ai/api/v1", "", "", false, "Authorization", "Use an OpenRouter API key (openrouter.ai/keys).",
                Arrays.asList(
                        new ToolSpec("openrouter_list_models", "List OpenRouter routed models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("openrouter_chat_completions", "Run OpenRouter chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("groq", new Template("groq", "Groq", AUTH_API_KEY, "", "", "", "https://api.groq.com/openai/v1/models", VERIFY_BEARER_API, "data", "", "https://api.groq.com/openai/v1", "", "", false, "Authorization", "Use a Groq API key (console.groq.com/keys).",
                Arrays.asList(
                        new ToolSpec("groq_list_models", "List Groq LPU models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("groq_chat_completions", "Run Groq chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("mistral", new Template("mistral", "Mistral AI", AUTH_API_KEY, "", "", "", "https://api.mistral.ai/v1/models", VERIFY_BEARER_API, "data", "", "https://api.mistral.ai/v1", "", "", false, "Authorization", "Use a Mistral API key (console.mistral.ai).",
                Arrays.asList(
                        new ToolSpec("mistral_list_models", "List Mistral models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("mistral_chat_completions", "Run Mistral chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("deepseek", new Template("deepseek", "DeepSeek", AUTH_API_KEY, "", "", "", "https://api.deepseek.com/models", VERIFY_BEARER_API, "data", "", "https://api.deepseek.com/v1", "", "", false, "Authorization", "Use a DeepSeek API key (platform.deepseek.com).",
                Arrays.asList(
                        new ToolSpec("deepseek_list_models", "List DeepSeek models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("deepseek_chat_completions", "Run DeepSeek chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("xai", new Template("xai", "xAI", AUTH_API_KEY, "", "", "", "https://api.x.ai/v1/models", VERIFY_BEARER_API, "data", "", "https://api.x.ai/v1", "", "", false, "Authorization", "Use an xAI API key (console.x.ai).",
                Arrays.asList(
                        new ToolSpec("xai_list_models", "List Grok models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("xai_chat_completions", "Run Grok chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("perplexity", new Template("perplexity", "Perplexity", AUTH_API_KEY, "", "", "", "", VERIFY_BEARER_API, "", "", "https://api.perplexity.ai", "", "", false, "Authorization", "Use a Perplexity API key (perplexity.ai/settings/api).",
                Arrays.asList(new ToolSpec("perplexity_chat_completions", "Run Perplexity search-augmented chat", "POST", "/chat/completions", SCOPE_BEARER_ONLY)), false));

        m.put("together", new Template("together", "Together AI", AUTH_API_KEY, "", "", "", "https://api.together.xyz/v1/models", VERIFY_BEARER_API, "", "", "https://api.together.xyz/v1", "", "", false, "Authorization", "Use a Together AI API key.",
                Arrays.asList(
                        new ToolSpec("together_list_models", "List Together AI models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("together_chat_completions", "Run Together AI chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("fireworks", new Template("fireworks", "Fireworks AI", AUTH_API_KEY, "", "", "", "https://api.fireworks.ai/inference/v1/models", VERIFY_BEARER_API, "data", "", "https://api.fireworks.ai/inference/v1", "", "", false, "Authorization", "Use a Fireworks AI API key.",
                Arrays.asList(
                        new ToolSpec("fireworks_list_models", "List Fireworks AI models", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("fireworks_chat_completions", "Run Fireworks AI chat completion", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        m.put("cohere", new Template("cohere", "Cohere", AUTH_API_KEY, "", "", "", "https://api.cohere.com/v2/models", VERIFY_BEARER_API, "models", "", "https://api.cohere.com/v2", "", "", false, "Authorization", "Use a Cohere API key.",
                Arrays.asList(new ToolSpec("cohere_list_models", "List Cohere models", "GET", "/models", SCOPE_BEARER_ONLY)), false));

        m.put("azure-openai", new Template("azure-openai", "Azure OpenAI", AUTH_API_KEY, "", "", "", "", VERIFY_BEARER_API, "", "", "https://YOUR-RESOURCE.openai.azure.com", "", "", false, "api-key", "Use an Azure OpenAI deployment key + URL.",
                Arrays.asList(new ToolSpec("azure_chat_completions", "Call Azure OpenAI deployment", "POST", "/chat/completions", SCOPE_BEARER_ONLY)), false));

        m.put("custom", new Template("custom", "OpenAI-Compatible Gateway (/v1)", AUTH_API_KEY, "", "", "", "", VERIFY_BEARER_API, "data", "", "https://api.example.com/v1", "", "", false, "Authorization", "Any OpenAI-compatible /v1 gateway.",
                Arrays.asList(
                        new ToolSpec("custom_list_models", "List models on OpenAI-compatible gateway", "GET", "/models", SCOPE_BEARER_ONLY),
                        new ToolSpec("custom_chat_completions", "Send chat completion to OpenAI-compatible gateway", "POST", "/chat/completions", SCOPE_BEARER_ONLY)
                ), false));

        return Collections.unmodifiableMap(m);
    }
}
