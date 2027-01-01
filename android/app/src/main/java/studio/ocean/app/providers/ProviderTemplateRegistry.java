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
 * Registry of pre-built service login/API templates and user-created custom connections.
 *
 * Drives:
 *  - Built-in WebView login redirect URLs & login-completion detection patterns.
 *  - Distinct cookie-session vs Bearer API live verification endpoints.
 *  - Dynamic tool manifests exposed inside Providers and Ocean's /mcp server once connected.
 *
 * Zero hardcoded secrets or external credential storage; only structural metadata lives here.
 */
public final class ProviderTemplateRegistry {
    public static final String AUTH_OAUTH_PKCE = "oauth_pkce";
    public static final String AUTH_DEVICE_FLOW = "device_flow";
    public static final String AUTH_WEBVIEW_COOKIE = "webview_cookie";
    public static final String AUTH_API_KEY = "api_key";

    public static final String VERIFY_COOKIE_SESSION = "cookie_session";
    public static final String VERIFY_BEARER_API = "bearer_api";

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

        public ToolSpec(@NonNull String name, @NonNull String description,
                        @NonNull String method, @NonNull String path) {
            this.name = name;
            this.description = description;
            this.method = method.toUpperCase(Locale.ROOT);
            this.path = path;
        }

        public JSONObject toJson() throws Exception {
            return new JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("method", method)
                    .put("path", path);
        }

        public static ToolSpec fromJson(JSONObject o) {
            if (o == null) return null;
            String n = o.optString("name", "").trim();
            if (n.isEmpty()) return null;
            return new ToolSpec(
                    n,
                    o.optString("description", "Connected provider operation"),
                    o.optString("method", "GET"),
                    o.optString("path", "/")
            );
        }
    }

    public static final class ConnectedTool {
        public final String providerId;
        public final String providerName;
        public final String baseUrl;
        public final String verifyMethod;
        public final ToolSpec spec;

        public ConnectedTool(String providerId, String providerName, String baseUrl,
                             String verifyMethod, ToolSpec spec) {
            this.providerId = providerId;
            this.providerName = providerName;
            this.baseUrl = baseUrl;
            this.verifyMethod = verifyMethod;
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
        public final String apiBaseUrl;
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
                        @Nullable String apiBaseUrl,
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
            this.apiBaseUrl = nonNull(apiBaseUrl);
            this.toolsManifest = toolsManifest != null
                    ? Collections.unmodifiableList(new ArrayList<>(toolsManifest))
                    : Collections.emptyList();
            this.isCustom = isCustom;
        }

        public String preferredVerifyUrl(String method) {
            if (VERIFY_COOKIE_SESSION.equals(method)) {
                if (!verifyUrlCookie.isEmpty()) return verifyUrlCookie;
                if (!loginUrl.isEmpty()) return originOf(loginUrl) + "/";
                return apiBaseUrl;
            }
            if (!verifyUrlBearer.isEmpty()) return verifyUrlBearer;
            if (!apiBaseUrl.isEmpty()) return stripTrailingSlash(apiBaseUrl) + "/models";
            return verifyUrlCookie;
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
                    .put("api_base_url", apiBaseUrl)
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
                    id,
                    name,
                    o.optString("auth_mode", AUTH_WEBVIEW_COOKIE),
                    o.optString("login_url", ""),
                    o.optString("success_url_pattern", ""),
                    o.optString("verify_url_cookie", ""),
                    o.optString("verify_url_bearer", ""),
                    o.optString("verify_method", VERIFY_COOKIE_SESSION),
                    o.optString("api_base_url", ""),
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
            String raw = prefs.getString(KEY_TEMPLATES, "[]");
            JSONArray arr = new JSONArray(raw);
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
            SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREF_CUSTOM, Context.MODE_PRIVATE);
            prefs.edit().putString(KEY_TEMPLATES, arr.toString()).apply();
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
            SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREF_CUSTOM, Context.MODE_PRIVATE);
            prefs.edit().putString(KEY_TEMPLATES, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    public static List<Template> all(@Nullable Context context) {
        LinkedHashMap<String, Template> map = new LinkedHashMap<>(BUILTINS);
        for (Template custom : loadCustom(context)) {
            map.put(custom.id, custom);
        }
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

    /** Creates a custom template with sensible defaults for missing verify URL and MCP tools manifest. */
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

        String successPattern = "";
        if (!cleanLogin.isEmpty()) {
            String host = hostOf(cleanLogin);
            if (!host.isEmpty()) successPattern = host;
        }

        List<ToolSpec> tools = new ArrayList<>();
        if (!cleanApi.isEmpty()) {
            if (cleanApi.contains("/v1")) {
                tools.add(new ToolSpec(id + "_list_models", "List available models from " + name, "GET", "/models"));
                tools.add(new ToolSpec(id + "_chat_completions", "Send chat completion via " + name, "POST", "/chat/completions"));
            } else {
                tools.add(new ToolSpec(id + "_api_get", "GET authenticated resource from " + name, "GET", ""));
            }
        } else {
            tools.add(new ToolSpec(id + "_session_check", "Verify active session for " + name, "GET", ""));
        }

        String verifyCookie = AUTH_WEBVIEW_COOKIE.equals(authMode) ? cleanVerify : cleanLogin;
        String verifyBearer = AUTH_WEBVIEW_COOKIE.equals(authMode) ? cleanApi : cleanVerify;

        return new Template(id, name, authMode, cleanLogin, successPattern,
                verifyCookie, verifyBearer, verifyMethod, cleanApi, tools, true);
    }

    /**
     * Pure JVM-testable login-completion detector for built-in WebView onPageFinished().
     * Returns true ONLY when the URL is on the target domain (or matches successUrlPattern)
     * and has left common login/signin/auth/2FA paths.
     */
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
        try {
            curUri = URI.create(cur);
        } catch (Exception e) {
            return false;
        }
        String curHost = curUri.getHost() == null ? "" : curUri.getHost().toLowerCase(Locale.ROOT);
        String curPath = curUri.getPath() == null ? "/" : curUri.getPath().toLowerCase(Locale.ROOT);
        if (curHost.isEmpty()) return false;

        // Still on an auth/login/challenge step -> NOT finished yet
        if (isAuthPath(curPath)) return false;

        // Exact verify cookie page hit (when not an auth path)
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

        // Custom pattern check (host substring or regex starting with ^)
        if (successUrlPattern != null && !successUrlPattern.trim().isEmpty()) {
            String pat = successUrlPattern.trim();
            if (pat.startsWith("^")) {
                try {
                    return cur.matches(pat);
                } catch (Exception ignored) {}
            } else {
                String patLower = pat.toLowerCase(Locale.ROOT);
                if (curHost.equals(patLower) || curHost.endsWith("." + patLower) || curLower.startsWith(patLower)) {
                    return true;
                }
            }
        }

        // Fallback: same host as loginUrl and left auth path
        if (loginUrl != null && !loginUrl.trim().isEmpty()) {
            String loginHost = hostOf(loginUrl);
            if (!loginHost.isEmpty() && (curHost.equals(loginHost) || curHost.endsWith("." + loginHost))) {
                return true;
            }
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

    /** Returns every tool exposed by currently CONNECTED providers (including custom templates). */
    public static List<ConnectedTool> listConnectedTools(@NonNull Context context) {
        List<ConnectedTool> out = new ArrayList<>();
        ProviderConnectionStore store = new ProviderConnectionStore(context);
        for (ProviderConnection conn : store.listAll()) {
            if (conn.status != ConnectionStatus.CONNECTED) continue;
            Template t = find(context, conn.providerId);
            String provName = t != null ? t.name : conn.providerId;
            String baseUrl = (conn.baseUrl != null && !conn.baseUrl.isEmpty())
                    ? conn.baseUrl
                    : (t != null ? t.apiBaseUrl : "");
            boolean isCookieRef = conn.credentialRef != null && conn.credentialRef.startsWith("fallback_session_");
            String method = isCookieRef ? VERIFY_COOKIE_SESSION : VERIFY_BEARER_API;
            if (t != null && !t.toolsManifest.isEmpty()) {
                for (ToolSpec spec : t.toolsManifest) {
                    out.add(new ConnectedTool(conn.providerId, provName, baseUrl, method, spec));
                }
            } else {
                String cleanId = safeId(conn.providerId);
                out.add(new ConnectedTool(conn.providerId, provName, baseUrl, method,
                        new ToolSpec(cleanId + "_list_models", "List models on " + provName, "GET", "/models")));
            }
        }
        return out;
    }

    /** Builds a ProviderDescriptor so custom connections seamlessly render in ProvidersConnectActivity. */
    public static ProviderDescriptor descriptorForCustom(@NonNull Template t, int iconRes) {
        return new ProviderDescriptor(
                t.id,
                t.name,
                t.authModeLabel() + (t.apiBaseUrl.isEmpty() ? "" : " · " + t.apiBaseUrl),
                t.apiBaseUrl.isEmpty() ? t.loginUrl : t.apiBaseUrl,
                "custom",
                Collections.singletonList(
                        AUTH_API_KEY.equals(t.authMode)
                                ? studio.ocean.app.providers.model.AuthStrategy.API_KEY
                                : studio.ocean.app.providers.model.AuthStrategy.CUSTOM_ENDPOINT),
                "API key, Bearer token, or WebView session cookie",
                iconRes,
                false,
                null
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

    private static String originOf(String url) {
        try {
            URI u = URI.create(url.trim());
            if (u.getScheme() == null || u.getHost() == null) return "";
            int port = u.getPort();
            return u.getScheme() + "://" + u.getHost() + (port > 0 ? ":" + port : "");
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

        m.put("github", new Template(
                "github", "GitHub", AUTH_DEVICE_FLOW,
                "https://github.com/login",
                "github.com",
                "https://github.com/settings/profile",
                "https://api.github.com/user",
                VERIFY_COOKIE_SESSION,
                "https://api.github.com",
                Arrays.asList(
                        new ToolSpec("github_user_profile", "Fetch authenticated GitHub user profile", "GET", "/user"),
                        new ToolSpec("github_list_repos", "List repositories for authenticated user", "GET", "/user/repos?per_page=30&sort=updated"),
                        new ToolSpec("github_get_repo", "Inspect a GitHub repository", "GET", "/repos/{owner}/{repo}"),
                        new ToolSpec("github_search_repos", "Search GitHub repositories", "GET", "/search/repositories?q={query}"),
                        new ToolSpec("github_list_issues", "List open issues in a repository", "GET", "/repos/{owner}/{repo}/issues")
                ),
                false
        ));

        m.put("cloudflare", new Template(
                "cloudflare", "Cloudflare", AUTH_OAUTH_PKCE,
                "https://dash.cloudflare.com/login",
                "dash.cloudflare.com",
                "https://dash.cloudflare.com/",
                "https://api.cloudflare.com/client/v4/user/tokens/verify",
                VERIFY_COOKIE_SESSION,
                "https://api.cloudflare.com/client/v4",
                Arrays.asList(
                        new ToolSpec("cloudflare_verify_token", "Verify Cloudflare API token status", "GET", "/user/tokens/verify"),
                        new ToolSpec("cloudflare_list_accounts", "List accessible Cloudflare accounts", "GET", "/accounts"),
                        new ToolSpec("cloudflare_list_zones", "List Cloudflare DNS zones", "GET", "/zones"),
                        new ToolSpec("cloudflare_list_workers", "List Workers scripts for an account", "GET", "/accounts/{account_id}/workers/scripts"),
                        new ToolSpec("cloudflare_user_info", "Read Cloudflare user metadata", "GET", "/user")
                ),
                false
        ));

        m.put("openai", new Template(
                "openai", "OpenAI", AUTH_OAUTH_PKCE,
                "https://chatgpt.com/auth/login",
                "chatgpt.com",
                "https://chatgpt.com/",
                "https://api.openai.com/v1/models",
                VERIFY_BEARER_API,
                "https://api.openai.com/v1",
                Arrays.asList(
                        new ToolSpec("openai_list_models", "List available OpenAI models", "GET", "/models"),
                        new ToolSpec("openai_chat_completions", "Run OpenAI chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("anthropic", new Template(
                "anthropic", "Anthropic", AUTH_API_KEY,
                "https://claude.ai/login",
                "claude.ai",
                "https://claude.ai/chats",
                "https://api.anthropic.com/v1/models",
                VERIFY_BEARER_API,
                "https://api.anthropic.com/v1",
                Arrays.asList(
                        new ToolSpec("anthropic_list_models", "List available Anthropic models", "GET", "/models"),
                        new ToolSpec("anthropic_messages", "Call Anthropic messages API", "POST", "/messages")
                ),
                false
        ));

        m.put("google", new Template(
                "google", "Google Gemini", AUTH_API_KEY,
                "https://accounts.google.com/",
                "aistudio.google.com",
                "https://aistudio.google.com/",
                "https://generativelanguage.googleapis.com/v1beta/models",
                VERIFY_BEARER_API,
                "https://generativelanguage.googleapis.com",
                Arrays.asList(
                        new ToolSpec("google_list_models", "List Gemini models", "GET", "/v1beta/models")
                ),
                false
        ));

        m.put("antigravity", new Template(
                "antigravity", "Google Antigravity CLI", AUTH_OAUTH_PKCE,
                "https://antigravity.google",
                "antigravity.google",
                "https://antigravity.google/",
                "https://generativelanguage.googleapis.com/v1beta/models",
                VERIFY_BEARER_API,
                "https://generativelanguage.googleapis.com",
                Arrays.asList(new ToolSpec("antigravity_list_models", "List Antigravity models", "GET", "/v1beta/models")),
                false
        ));

        m.put("antigravity_ide", new Template(
                "antigravity_ide", "Google Antigravity IDE", AUTH_OAUTH_PKCE,
                "https://antigravity.google",
                "antigravity.google",
                "https://antigravity.google/",
                "https://generativelanguage.googleapis.com/v1beta/models",
                VERIFY_BEARER_API,
                "https://antigravity.google",
                Arrays.asList(new ToolSpec("antigravity_ide_status", "Read Antigravity IDE status", "GET", "/")),
                false
        ));

        m.put("antigravity_20", new Template(
                "antigravity_20", "Google Antigravity Models", AUTH_OAUTH_PKCE,
                "https://antigravity.google",
                "antigravity.google",
                "https://antigravity.google/",
                "https://generativelanguage.googleapis.com/v1beta/models",
                VERIFY_BEARER_API,
                "https://generativelanguage.googleapis.com",
                Arrays.asList(new ToolSpec("antigravity_20_list_models", "List Antigravity 2.0 models", "GET", "/v1beta/models")),
                false
        ));

        m.put("kimi", new Template(
                "kimi", "Kimi Code", AUTH_DEVICE_FLOW,
                "https://kimi.moonshot.cn/",
                "kimi.moonshot.cn",
                "https://kimi.moonshot.cn/",
                "https://api.moonshot.cn/v1/models",
                VERIFY_BEARER_API,
                "https://api.moonshot.cn/v1",
                Arrays.asList(
                        new ToolSpec("kimi_list_models", "List Moonshot Kimi models", "GET", "/models"),
                        new ToolSpec("kimi_chat_completions", "Run Kimi chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("openrouter", new Template(
                "openrouter", "OpenRouter", AUTH_API_KEY,
                "https://openrouter.ai/keys",
                "openrouter.ai",
                "https://openrouter.ai/settings",
                "https://openrouter.ai/api/v1/auth/key",
                VERIFY_BEARER_API,
                "https://openrouter.ai/api/v1",
                Arrays.asList(
                        new ToolSpec("openrouter_list_models", "List OpenRouter routed models", "GET", "/models"),
                        new ToolSpec("openrouter_chat_completions", "Run OpenRouter chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("groq", new Template(
                "groq", "Groq", AUTH_API_KEY,
                "https://console.groq.com/keys",
                "console.groq.com",
                "https://console.groq.com/keys",
                "https://api.groq.com/openai/v1/models",
                VERIFY_BEARER_API,
                "https://api.groq.com/openai/v1",
                Arrays.asList(
                        new ToolSpec("groq_list_models", "List Groq LPU models", "GET", "/models"),
                        new ToolSpec("groq_chat_completions", "Run Groq chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("mistral", new Template(
                "mistral", "Mistral AI", AUTH_API_KEY,
                "https://console.mistral.ai/",
                "console.mistral.ai",
                "https://console.mistral.ai/",
                "https://api.mistral.ai/v1/models",
                VERIFY_BEARER_API,
                "https://api.mistral.ai/v1",
                Arrays.asList(
                        new ToolSpec("mistral_list_models", "List Mistral models", "GET", "/models"),
                        new ToolSpec("mistral_chat_completions", "Run Mistral chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("deepseek", new Template(
                "deepseek", "DeepSeek", AUTH_API_KEY,
                "https://platform.deepseek.com/",
                "platform.deepseek.com",
                "https://platform.deepseek.com/",
                "https://api.deepseek.com/models",
                VERIFY_BEARER_API,
                "https://api.deepseek.com/v1",
                Arrays.asList(
                        new ToolSpec("deepseek_list_models", "List DeepSeek models", "GET", "/models"),
                        new ToolSpec("deepseek_chat_completions", "Run DeepSeek chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("xai", new Template(
                "xai", "xAI", AUTH_API_KEY,
                "https://console.x.ai/",
                "console.x.ai",
                "https://console.x.ai/",
                "https://api.x.ai/v1/models",
                VERIFY_BEARER_API,
                "https://api.x.ai/v1",
                Arrays.asList(
                        new ToolSpec("xai_list_models", "List Grok models", "GET", "/models"),
                        new ToolSpec("xai_chat_completions", "Run Grok chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("perplexity", new Template(
                "perplexity", "Perplexity", AUTH_API_KEY,
                "https://www.perplexity.ai/settings/api",
                "perplexity.ai",
                "https://www.perplexity.ai/settings/api",
                "https://api.perplexity.ai/chat/completions",
                VERIFY_BEARER_API,
                "https://api.perplexity.ai",
                Arrays.asList(new ToolSpec("perplexity_chat_completions", "Run Perplexity search-augmented chat", "POST", "/chat/completions")),
                false
        ));

        m.put("together", new Template(
                "together", "Together AI", AUTH_API_KEY,
                "https://api.together.xyz/",
                "api.together.xyz",
                "https://api.together.xyz/",
                "https://api.together.xyz/v1/models",
                VERIFY_BEARER_API,
                "https://api.together.xyz/v1",
                Arrays.asList(
                        new ToolSpec("together_list_models", "List Together AI models", "GET", "/models"),
                        new ToolSpec("together_chat_completions", "Run Together AI chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("fireworks", new Template(
                "fireworks", "Fireworks AI", AUTH_API_KEY,
                "https://fireworks.ai/",
                "fireworks.ai",
                "https://fireworks.ai/",
                "https://api.fireworks.ai/inference/v1/models",
                VERIFY_BEARER_API,
                "https://api.fireworks.ai/inference/v1",
                Arrays.asList(
                        new ToolSpec("fireworks_list_models", "List Fireworks AI models", "GET", "/models"),
                        new ToolSpec("fireworks_chat_completions", "Run Fireworks AI chat completion", "POST", "/chat/completions")
                ),
                false
        ));

        m.put("cohere", new Template(
                "cohere", "Cohere", AUTH_API_KEY,
                "https://dashboard.cohere.com/",
                "dashboard.cohere.com",
                "https://dashboard.cohere.com/",
                "https://api.cohere.com/v2/models",
                VERIFY_BEARER_API,
                "https://api.cohere.com/v2",
                Arrays.asList(new ToolSpec("cohere_list_models", "List Cohere models", "GET", "/models")),
                false
        ));

        m.put("azure-openai", new Template(
                "azure-openai", "Azure OpenAI", AUTH_API_KEY,
                "https://portal.azure.com/",
                "portal.azure.com",
                "https://portal.azure.com/",
                "",
                VERIFY_BEARER_API,
                "https://YOUR-RESOURCE.openai.azure.com",
                Arrays.asList(new ToolSpec("azure_chat_completions", "Call Azure OpenAI deployment", "POST", "/chat/completions")),
                false
        ));

        m.put("custom", new Template(
                "custom", "OpenAI-Compatible Gateway (/v1)", AUTH_API_KEY,
                "",
                "",
                "",
                "",
                VERIFY_BEARER_API,
                "https://api.example.com/v1",
                Arrays.asList(
                        new ToolSpec("custom_list_models", "List models on OpenAI-compatible gateway", "GET", "/models"),
                        new ToolSpec("custom_chat_completions", "Send chat completion to OpenAI-compatible gateway", "POST", "/chat/completions")
                ),
                false
        ));

        return Collections.unmodifiableMap(m);
    }
}
