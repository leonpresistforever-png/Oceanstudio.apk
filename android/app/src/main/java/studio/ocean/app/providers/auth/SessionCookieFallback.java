package studio.ocean.app.providers.auth;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.json.JSONObject;
import studio.ocean.app.browser.BrowserActivity;
import studio.ocean.app.mcp.OceanMcpHostService;
import studio.ocean.app.providers.ProviderRegistry;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.model.AuthStrategy;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.model.ProviderDescriptor;
import studio.ocean.app.providers.model.QuotaSnapshot;
import studio.ocean.app.providers.state.CredentialRecord;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;

/**
 * Built-in WebView session capture + secondary manual login-cookie / Bearer token connector.
 *
 * Strict privacy & verification contract:
 *  - Opens official login pages inside Ocean's EXISTING built-in BrowserActivity (never Intent.ACTION_VIEW).
 *  - Captures cookies directly from CookieManager.getInstance().getCookie() + flush() on user action.
 *  - Strips accidental whitespace/line breaks on manual paste (no CRLF left in headers).
 *  - Live verification distinguishes Cookie Session (web HTML/JSON, rejects 3xx/login forms) vs Bearer API.
 *  - Encrypts credentials strictly on-device via Android Keystore AES-256-GCM (CredentialVault).
 *  - Mirrors sealed v2_gcm ciphertext to ~/auth.json (0600) ONLY when user opts in.
 *  - Never logs cookie or token values.
 */
public final class SessionCookieFallback {
    private static final int BG_SHEET = 0xFF101619;
    private static final int BG_INPUT = 0xFF070A0C;
    private static final int BG_WARN = 0xFF2B1114;
    private static final int BORDER_WARN = 0xFFEF4444;
    private static final int TEXT_WARN = 0xFFFCA5A5;
    private static final int BORDER_SUBTLE = 0xFF223037;
    private static final int ACCENT_MINT = 0xFF2ED4A7;
    private static final int TEXT_PRIMARY = 0xFFF1F5F7;
    private static final int TEXT_MUTED = 0xFF8C9AA2;
    private static final int TEXT_ON_MINT = 0xFF052019;

    private static final Pattern PASSWORD_INPUT_PATTERN =
            Pattern.compile("<input[^>]*type\\s*=\\s*[\"']?password", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOGIN_TITLE_PATTERN =
            Pattern.compile("<title[^>]*>[^<]*(sign\\s*in|log\\s*in|login|create\\s+account|just\\s+a\\s+moment)[^<]*</title>", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOGIN_FORM_ACTION_PATTERN =
            Pattern.compile("<form[^>]*action\\s*=\\s*[\"'][^\"']*(/login|/signin|/sign-in|/session|/auth)[^\"']*[\"']", Pattern.CASE_INSENSITIVE);

    public static final class VerifyResult {
        public final boolean ok;
        public final int httpCode;
        public final String message;
        public VerifyResult(boolean ok, int httpCode, String message) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.message = message;
        }
    }

    private SessionCookieFallback() {}

    public static String vaultRefKey(String targetId) {
        return "fallback_session_" + safeId(targetId);
    }

    public static boolean hasStoredSession(Context ctx, String targetId) {
        return new CredentialVault(ctx.getApplicationContext()).exists(vaultRefKey(targetId));
    }

    /** Decrypts the stored device-bound session credential strictly in memory for authorized provider calls. */
    @Nullable
    public static String getDecryptedCredential(Context ctx, String targetId) {
        return new CredentialVault(ctx.getApplicationContext()).retrieve(vaultRefKey(targetId));
    }

    /** Applies Cookie or Authorization: Bearer header from encrypted fallback storage onto an outgoing HTTPS request. */
    public static boolean applyAuthHeader(Context ctx, String targetId, HttpURLConnection conn) {
        return applyAuthHeader(ctx, targetId, conn, null);
    }

    public static boolean applyAuthHeader(Context ctx, String targetId, HttpURLConnection conn, @Nullable String verifyMethod) {
        String clean = sanitizeCredential(getDecryptedCredential(ctx, targetId));
        if (clean == null || conn == null) return false;
        boolean useCookie = ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMethod)
                || (verifyMethod == null && looksLikeCookieHeader(clean));
        if (useCookie) {
            conn.setRequestProperty("Cookie", clean);
        } else {
            String bearer = clean.toLowerCase(Locale.ROOT).startsWith("bearer ") ? clean : "Bearer " + clean;
            conn.setRequestProperty("Authorization", bearer);
        }
        return true;
    }

    public static boolean looksLikeCookieHeader(@Nullable String clean) {
        if (clean == null || clean.isEmpty()) return false;
        String lower = clean.toLowerCase(Locale.ROOT);
        if (lower.startsWith("bearer ")) return false;
        // Cookie headers have name=value pairs; opaque bearer tokens usually do not (except rare base64 padding at end).
        int eq = clean.indexOf('=');
        return eq > 0 && !clean.substring(eq).matches("=+$");
    }

    /** Returns true for well-known API hosts that strictly require Bearer/API-key auth and reject browser cookies (HTTP 401). */
    public static boolean isBearerOnlyApiUrl(@Nullable String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String lower = url.trim().toLowerCase(Locale.ROOT);
        String[] hosts = {
                "api.groq.com", "api.mistral.ai", "api.openai.com", "api.anthropic.com",
                "api.github.com", "generativelanguage.googleapis.com", "api.cloudflare.com",
                "api.vercel.com", "api.deepseek.com", "api.x.ai", "api.together.xyz",
                "api.fireworks.ai", "api.cohere.com", "api.perplexity.ai", "openrouter.ai/api/",
                "api.moonshot.cn"
        };
        for (String h : hosts) {
            if (lower.contains(h)) return true;
        }
        return false;
    }

    public static void revoke(Context ctx, String targetId) {
        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        vault.delete(vaultRefKey(targetId));
        vault.deleteRecord(safeId(targetId));
        ProviderConnectionStore store = new ProviderConnectionStore(app);
        for (ProviderConnection c : store.listAll()) {
            if (safeId(targetId).equals(c.providerId) && vaultRefKey(targetId).equals(c.credentialRef)) {
                store.delete(c.id);
            }
        }
        new OceanAuthJsonStore(app).sync();
        OceanMcpHostService.notifyToolsChanged();
    }

    public static String loginUrlFor(String targetId) {
        ProviderTemplateRegistry.Template t = ProviderTemplateRegistry.find(null, targetId);
        if (t != null && !t.loginUrl.isEmpty()) return t.loginUrl;
        String id = safeId(targetId);
        if (id.contains("cloudflare")) return "https://dash.cloudflare.com/login";
        if (id.contains("github")) return "https://github.com/login";
        if (id.contains("openai")) return "https://chatgpt.com/auth/login";
        if (id.contains("anthropic")) return "https://claude.ai/login";
        if (id.contains("google") || id.contains("antigravity")) return "https://accounts.google.com/";
        if (id.contains("kimi")) return "https://kimi.moonshot.cn/";
        if (id.contains("openrouter")) return "https://openrouter.ai/keys";
        if (id.contains("groq")) return "https://console.groq.com/keys";
        if (id.contains("mistral")) return "https://console.mistral.ai/";
        if (id.contains("deepseek")) return "https://platform.deepseek.com/";
        return "";
    }

    public static String verifyUrlFor(String targetId) {
        return verifyUrlFor(targetId, ProviderTemplateRegistry.VERIFY_BEARER_API);
    }

    public static String verifyUrlFor(String targetId, String verifyMethod) {
        ProviderTemplateRegistry.Template t = ProviderTemplateRegistry.find(null, targetId);
        if (t != null) {
            String url = t.preferredVerifyUrl(verifyMethod);
            if (url != null && !url.isEmpty()) return url;
        }
        String id = safeId(targetId);
        if (ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMethod)) {
            if (id.contains("cloudflare")) return "https://dash.cloudflare.com/";
            if (id.contains("github")) return "https://github.com/settings/profile";
            if (id.contains("openai")) return "https://chatgpt.com/";
            if (id.contains("anthropic")) return "https://claude.ai/chats";
            return "";
        }
        if (id.contains("cloudflare")) return "https://api.cloudflare.com/client/v4/user/tokens/verify";
        if (id.contains("github")) return "https://api.github.com/user";
        if (id.contains("openai")) return "https://api.openai.com/v1/models";
        if (id.contains("anthropic")) return "https://api.anthropic.com/v1/models";
        if (id.contains("google") || id.contains("antigravity")) return "https://generativelanguage.googleapis.com/v1beta/models";
        if (id.contains("openrouter")) return "https://openrouter.ai/api/v1/auth/key";
        if (id.contains("groq")) return "https://api.groq.com/openai/v1/models";
        if (id.contains("mistral")) return "https://api.mistral.ai/v1/models";
        if (id.contains("deepseek")) return "https://api.deepseek.com/models";
        return "";
    }

    /**
     * Sanitizes pasted cookies or Bearer tokens:
     *  - Rejects null, NUL bytes (\0), or values shorter than 8 characters.
     *  - Strips accidental leading/trailing whitespace and embedded CR/LF newlines
     *    (cookie headers collapse line breaks into spaces; bare tokens strip whitespace/newlines)
     *    so mobile copy/paste wraps never break validation while CRLF header injection stays impossible.
     *  - Strips optional leading "Cookie:" or "Authorization:" header prefixes.
     */
    @Nullable
    public static String sanitizeCredential(@Nullable String raw) {
        if (raw == null || raw.indexOf('\0') >= 0) return null;
        String collapsed = raw.trim();
        if (collapsed.isEmpty()) return null;

        String lowerPrefix = collapsed.toLowerCase(Locale.ROOT);
        if (lowerPrefix.startsWith("cookie:")) {
            collapsed = collapsed.substring(7).trim();
        } else if (lowerPrefix.startsWith("authorization:")) {
            collapsed = collapsed.substring(14).trim();
        }

        // Preserve "Bearer <token>" spacing while stripping wrapped CR/LF from copy/paste.
        boolean explicitBearer = collapsed.toLowerCase(Locale.ROOT).startsWith("bearer ");
        if (explicitBearer) {
            String tok = collapsed.substring(7).replaceAll("[\\r\\n\\t ]+", "");
            return tok.length() >= 8 ? "Bearer " + tok : null;
        }

        boolean hasCookiePairs = collapsed.indexOf('=') > 0 && !collapsed.matches("^[A-Za-z0-9+/=\\r\\n\\s_-]+$");
        if (!hasCookiePairs) {
            // Check if it looks like "name=value" or "a=1; b=2" vs padded base64 token
            String noNl = collapsed.replaceAll("[\\r\\n]+", " ").replaceAll("\\s+", " ").trim();
            if (looksLikeCookieHeader(noNl)) {
                hasCookiePairs = true;
            }
        }

        String cleaned;
        if (hasCookiePairs) {
            cleaned = collapsed
                    .replaceAll("\\s*[\\r\\n]+\\s*", " ")
                    .replaceAll(";\\s*;", "; ")
                    .replaceAll("\\s{2,}", " ")
                    .trim();
            if (cleaned.endsWith(";")) cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        } else {
            cleaned = collapsed.replaceAll("[\\r\\n\\t ]+", "");
        }

        if (cleaned.indexOf('\r') >= 0 || cleaned.indexOf('\n') >= 0 || cleaned.indexOf('\0') >= 0) return null;
        return cleaned.length() >= 8 ? cleaned : null;
    }

    /** Merges multiple CookieManager header strings (e.g. page origin + API origin) preserving latest value per name. */
    @NonNull
    public static String mergeCookies(@Nullable String... cookieHeaders) {
        Map<String, String> jar = new LinkedHashMap<>();
        if (cookieHeaders != null) {
            for (String hdr : cookieHeaders) {
                if (hdr == null || hdr.trim().isEmpty()) continue;
                for (String part : hdr.split(";")) {
                    String p = part.trim();
                    int eq = p.indexOf('=');
                    if (eq <= 0) continue;
                    String k = p.substring(0, eq).trim();
                    String v = p.substring(eq + 1).trim();
                    if (!k.isEmpty()) jar.put(k, v);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /** Backwards-compatible auto-detect overload. */
    public static VerifyResult verifyLive(String verifyUrl, String credential) {
        return verifyLive(verifyUrl, credential, null, null, null);
    }

    /** Backwards-compatible 3-arg overload. */
    public static VerifyResult verifyLive(String verifyUrl, String credential, @Nullable String verifyMethod) {
        return verifyLive(verifyUrl, credential, verifyMethod, null, null);
    }

    /**
     * Real authenticated verification probe distinguishing:
     *  - cookie_session: sends Cookie: header, expects HTTP 200 (no 3xx redirect, no HTML login form,
     *    no empty JSON {}, and requires verifyJsonKey or verifyHtmlMarker when supplied!).
     *  - bearer_api: sends Authorization: Bearer <token>, expects 2xx JSON with no error/success=false
     *    and requires verifyJsonKey when supplied.
     */
    public static VerifyResult verifyLive(String verifyUrl,
                                          String credential,
                                          @Nullable String verifyMethod,
                                          @Nullable String verifyJsonKey,
                                          @Nullable String verifyHtmlMarker) {
        if (verifyUrl == null || verifyUrl.trim().isEmpty()) {
            return new VerifyResult(false, 0, "This provider has no verifiable session endpoint. Use its API key, OAuth, or official CLI.");
        }
        String urlStr = verifyUrl.trim();
        String lowerUrl = urlStr.toLowerCase(Locale.ROOT);
        boolean isLoopback = lowerUrl.startsWith("http://127.0.0.1:") || lowerUrl.startsWith("http://localhost:");
        if (!lowerUrl.startsWith("https://") && !isLoopback) {
            return new VerifyResult(false, 0, "Only HTTPS verification URLs are allowed (or local 127.0.0.1).");
        }
        String clean = sanitizeCredential(credential);
        if (clean == null) {
            return new VerifyResult(false, 0, "Invalid cookie/token format (empty or shorter than 8 characters).");
        }

        boolean cookieMode;
        if (ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMethod)) {
            cookieMode = true;
        } else if (ProviderTemplateRegistry.VERIFY_BEARER_API.equals(verifyMethod)) {
            cookieMode = false;
        } else {
            cookieMode = looksLikeCookieHeader(clean);
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) (isLoopback ? url.openConnection(java.net.Proxy.NO_PROXY) : url.openConnection());
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) OceanStudio/1.4");
            if (cookieMode) {
                conn.setRequestProperty("Accept", "application/json,text/html,application/xhtml+xml;q=0.9,*/*;q=0.8");
                conn.setRequestProperty("Cookie", clean);
            } else {
                conn.setRequestProperty("Accept", "application/json");
                String bearer = clean.toLowerCase(Locale.ROOT).startsWith("bearer ") ? clean : "Bearer " + clean;
                conn.setRequestProperty("Authorization", bearer);
            }

            int code = conn.getResponseCode();
            String location = conn.getHeaderField("Location");
            String contentType = conn.getContentType() == null ? "" : conn.getContentType().toLowerCase(Locale.ROOT);

            if (code >= 300 && code < 400) {
                String locHint = (location != null && !location.isEmpty()) ? " -> " + location : "";
                return new VerifyResult(false, code, "Rejected: server redirected (HTTP " + code + locHint + ") instead of authorizing.");
            }
            if (code < 200 || code >= 300) {
                return new VerifyResult(false, code, "Rejected by server (HTTP " + code + "). Check login session, token expiry, or scopes.");
            }

            String body = readLimited(conn.getInputStream(), 65536);
            String bodyTrim = body.trim();
            String bodyLower = bodyTrim.toLowerCase(Locale.ROOT);
            boolean looksHtml = contentType.contains("text/html")
                    || bodyLower.startsWith("<!doctype html")
                    || bodyLower.startsWith("<html");
            boolean hasJsonKey = verifyJsonKey != null && !verifyJsonKey.trim().isEmpty();
            boolean hasHtmlMarker = verifyHtmlMarker != null && !verifyHtmlMarker.trim().isEmpty();

            if (cookieMode) {
                if (looksHtml) {
                    if (isHtmlLoginPage(body)) {
                        return new VerifyResult(false, code, "Rejected: response looks like an unauthenticated login/challenge page.");
                    }
                    if (hasHtmlMarker && !matchesHtmlMarker(body, verifyHtmlMarker.trim())) {
                        return new VerifyResult(false, code, "Rejected: authenticated identity marker '" + verifyHtmlMarker.trim() + "' missing from page.");
                    }
                    return new VerifyResult(true, code, "Verified authenticated web session (HTTP " + code + ") on " + url.getHost() + ".");
                }
                if (contentType.contains("json") || bodyTrim.startsWith("{")) {
                    JSONObject obj = new JSONObject(bodyTrim);
                    if (obj.length() == 0) {
                        return new VerifyResult(false, code, "Rejected: endpoint returned empty JSON {} (not signed in).");
                    }
                    if (obj.has("success") && !obj.optBoolean("success", false)) {
                        return new VerifyResult(false, code, "Rejected: session API returned success=false.");
                    }
                    if (obj.has("error") && !obj.isNull("error")) {
                        return new VerifyResult(false, code, "Rejected: session API returned an error payload.");
                    }
                    if (hasJsonKey && (!obj.has(verifyJsonKey.trim()) || obj.isNull(verifyJsonKey.trim()))) {
                        return new VerifyResult(false, code, "Rejected: missing authenticated field '" + verifyJsonKey.trim() + "' in JSON.");
                    }
                    return new VerifyResult(true, code, "Verified JSON session identity (HTTP " + code + ") with " + url.getHost() + ".");
                }
                return new VerifyResult(false, code, "Rejected: unexpected non-JSON/non-HTML response.");
            } else {
                if (looksHtml) {
                    return new VerifyResult(false, code, "Rejected: Bearer API endpoint returned HTML instead of JSON.");
                }
                if (contentType.contains("json") || bodyTrim.startsWith("{")) {
                    JSONObject obj = new JSONObject(bodyTrim);
                    if (obj.length() == 0) {
                        return new VerifyResult(false, code, "Rejected: API returned empty JSON {}.");
                    }
                    if (obj.has("success") && !obj.optBoolean("success", false)) {
                        return new VerifyResult(false, code, "Rejected: API returned success=false.");
                    }
                    if (obj.has("error") && !obj.isNull("error")) {
                        return new VerifyResult(false, code, "Rejected: API returned an error payload.");
                    }
                    if (hasJsonKey && (!obj.has(verifyJsonKey.trim()) || obj.isNull(verifyJsonKey.trim()))) {
                        return new VerifyResult(false, code, "Rejected: missing expected field '" + verifyJsonKey.trim() + "' in API response.");
                    }
                }
                return new VerifyResult(true, code, "Verified Bearer API token (HTTP " + code + ") with " + url.getHost() + ".");
            }
        } catch (Exception e) {
            return new VerifyResult(false, 0, "Verification failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean matchesHtmlMarker(String html, String marker) {
        if (html == null || marker == null || marker.isEmpty()) return false;
        if ("user-login".equalsIgnoreCase(marker)) {
            return Pattern.compile("name\\s*=\\s*[\"']user-login[\"'][^>]*content\\s*=\\s*[\"']([^\"']+)[\"']",
                    Pattern.CASE_INSENSITIVE).matcher(html).find();
        }
        return html.toLowerCase(Locale.ROOT).contains(marker.toLowerCase(Locale.ROOT));
    }

    static boolean isHtmlLoginPage(@Nullable String html) {
        if (html == null || html.trim().isEmpty()) return true;
        if (PASSWORD_INPUT_PATTERN.matcher(html).find()) return true;
        if (LOGIN_TITLE_PATTERN.matcher(html).find()) return true;
        if (LOGIN_FORM_ACTION_PATTERN.matcher(html).find()) return true;
        String lower = html.toLowerCase(Locale.ROOT);
        if (lower.contains("cf-chl-") || lower.contains("challenge-platform") || lower.contains("login_field")) return true;
        return false;
    }

    /** Launches Ocean's EXISTING built-in WebView BrowserActivity in Auth Session Capture mode. */
    public static Intent createBrowserAuthIntent(@NonNull Context ctx,
                                                 @NonNull String targetId,
                                                 @NonNull String displayTitle,
                                                 @NonNull String loginUrl,
                                                 @Nullable String successUrlPattern,
                                                 @Nullable String verifyUrlCookie,
                                                 @Nullable String apiBaseUrl,
                                                 boolean optInAuthJson) {
        ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(ctx, targetId);
        String resolvedVerify = (verifyUrlCookie != null && !verifyUrlCookie.trim().isEmpty())
                ? verifyUrlCookie.trim()
                : (tmpl != null ? tmpl.preferredVerifyUrl(ProviderTemplateRegistry.VERIFY_COOKIE_SESSION) : loginUrl);
        String resolvedPattern = (successUrlPattern != null && !successUrlPattern.trim().isEmpty())
                ? successUrlPattern.trim()
                : (tmpl != null ? tmpl.successUrlPattern : "");
        String resolvedApi = (apiBaseUrl != null && !apiBaseUrl.trim().isEmpty())
                ? apiBaseUrl.trim()
                : (tmpl != null ? tmpl.baseUrlFor(true) : "");

        Intent intent = new Intent(ctx, BrowserActivity.class);
        intent.putExtra(BrowserActivity.EXTRA_INITIAL_URL, loginUrl);
        intent.putExtra(BrowserActivity.EXTRA_AUTH_CAPTURE_ID, safeId(targetId));
        intent.putExtra(BrowserActivity.EXTRA_AUTH_CAPTURE_NAME, displayTitle);
        intent.putExtra(BrowserActivity.EXTRA_AUTH_SUCCESS_PATTERN, resolvedPattern);
        intent.putExtra(BrowserActivity.EXTRA_AUTH_VERIFY_URL, resolvedVerify);
        intent.putExtra(BrowserActivity.EXTRA_AUTH_VERIFY_METHOD, ProviderTemplateRegistry.VERIFY_COOKIE_SESSION);
        intent.putExtra(BrowserActivity.EXTRA_AUTH_API_BASE_URL, resolvedApi);
        intent.putExtra(BrowserActivity.EXTRA_AUTH_OPT_IN_MIRROR, optInAuthJson);
        if (tmpl != null) {
            intent.putExtra(BrowserActivity.EXTRA_AUTH_VERIFY_JSON_KEY, tmpl.verifyJsonKey);
            intent.putExtra(BrowserActivity.EXTRA_AUTH_VERIFY_HTML_MARKER, tmpl.verifyHtmlMarker);
        }
        return intent;
    }

    public static void showDialog(@NonNull Activity activity,
                                  @NonNull String targetId,
                                  @NonNull String displayTitle,
                                  @Nullable String customLoginUrl,
                                  @Nullable String customVerifyUrl,
                                  @Nullable Runnable onConnected) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(activity, targetId);
        final String loginUrl = nonEmpty(customLoginUrl, loginUrlFor(targetId));
        final String templateCookieVerify = tmpl != null ? tmpl.verifyUrlCookie : verifyUrlFor(targetId, ProviderTemplateRegistry.VERIFY_COOKIE_SESSION);
        final String templateBearerVerify = tmpl != null ? tmpl.verifyUrlBearer : verifyUrlFor(targetId, ProviderTemplateRegistry.VERIFY_BEARER_API);
        final String sanitizedCustom = (customVerifyUrl != null && !isBearerOnlyApiUrl(customVerifyUrl)) ? customVerifyUrl.trim() : "";
        final String defaultCookieVerify = nonEmpty(sanitizedCustom, templateCookieVerify);
        final String defaultBearerVerify = nonEmpty(
                (customVerifyUrl != null && isBearerOnlyApiUrl(customVerifyUrl)) ? customVerifyUrl.trim() : "",
                templateBearerVerify);
        final String apiBaseUrl = tmpl != null ? tmpl.apiBaseUrl : "";
        final String successPattern = tmpl != null ? tmpl.successUrlPattern : "";
        final boolean isGroq = safeId(targetId).contains("groq")
                || loginUrl.toLowerCase(Locale.ROOT).contains("console.groq.com");

        // Never default to Browser Cookie when the provider has no cookie verification endpoint (e.g. Groq, Mistral, DeepSeek).
        final String[] verifyMode = {defaultCookieVerify.isEmpty()
                ? ProviderTemplateRegistry.VERIFY_BEARER_API
                : ProviderTemplateRegistry.VERIFY_COOKIE_SESSION};

        ScrollView scroll = new ScrollView(activity);
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(activity, 20), dp(activity, 16), dp(activity, 20), dp(activity, 24));
        sheet.setBackground(box(activity, BG_SHEET, 20, BORDER_SUBTLE));

        // Header
        TextView heading = label(activity, "Built-In Browser Login & Fallback", 18f, TEXT_PRIMARY);
        heading.setTypeface(null, Typeface.BOLD);
        sheet.addView(heading);
        TextView sub = label(activity, displayTitle + "  ·  Keystore AES-256-GCM Encrypted", 12f, TEXT_MUTED);
        sub.setPadding(0, dp(activity, 2), 0, dp(activity, 12));
        sheet.addView(sub);

        if (isGroq) {
            TextView groqHint = label(activity,
                    "Hint: On console.groq.com/keys, create/copy your gsk_… key and switch to Bearer / API Token (api.groq.com rejects browser cookies with 401).",
                    11.5f, ACCENT_MINT);
            groqHint.setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9));
            groqHint.setBackground(box(activity, 0xFF0E2923, 10, ACCENT_MINT));
            sheet.addView(groqHint);
            sheet.addView(space(activity, 10));
        }

        // PROMINENT RED SECURITY WARNING
        LinearLayout warn = new LinearLayout(activity);
        warn.setOrientation(LinearLayout.VERTICAL);
        warn.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
        warn.setBackground(box(activity, BG_WARN, 14, BORDER_WARN));
        TextView warnHead = label(activity, "⚠ SECURITY WARNING — READ CAREFULLY", 12f, BORDER_WARN);
        warnHead.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        TextView warnBody = label(activity,
                "Prefer official OAuth 2.0 / Device Flow / BYO API Keys whenever available. "
                        + "Browser cookies and session tokens grant account access if leaked.\n\n"
                        + "Privacy & liability confirmation: Ocean Studio is strictly a connection tool and "
                        + "does NOT own, upload, log, steal, or share your cookies. Captured sessions are sealed "
                        + "exclusively inside Android Keystore (AES-256-GCM) on your device and sent only to the "
                        + "endpoint you approve until you wipe them.",
                11.5f, TEXT_WARN);
        warnBody.setPadding(0, dp(activity, 6), 0, 0);
        warnBody.setLineSpacing(dp(activity, 2), 1.0f);
        warn.addView(warnHead);
        warn.addView(warnBody);
        sheet.addView(warn);
        sheet.addView(space(activity, 12));

        // Optional ~/auth.json mirror opt-in toggle
        CheckBox mirrorCb = new CheckBox(activity);
        mirrorCb.setText("Also mirror encrypted v2_gcm envelope to ~/auth.json (0600)");
        mirrorCb.setChecked(OceanAuthJsonStore.isCookieMirrorEnabled(activity));
        mirrorCb.setTextColor(TEXT_MUTED);
        mirrorCb.setTextSize(11f);
        sheet.addView(mirrorCb);
        sheet.addView(space(activity, 10));

        // Step 1: Launch BUILT-IN BrowserActivity (NO Intent.ACTION_VIEW)
        if (!loginUrl.isEmpty()) {
            Button openLogin = pillBtn(activity, "1. Sign In in Built-In Browser", ACCENT_MINT, TEXT_ON_MINT, 0);
            openLogin.setOnClickListener(v -> {
                boolean optInMirror = mirrorCb.isChecked();
                OceanAuthJsonStore.setCookieMirrorEnabled(activity, optInMirror);
                dialog.dismiss();
                Intent i = createBrowserAuthIntent(
                        activity, targetId, displayTitle, loginUrl,
                        successPattern, defaultCookieVerify, apiBaseUrl, optInMirror);
                activity.startActivity(i);
            });
            sheet.addView(openLogin, new LinearLayout.LayoutParams(-1, dp(activity, 46)));
            sheet.addView(space(activity, 14));
        }

        // Secondary Manual Paste Backup header
        TextView backupHdr = label(activity, "SECONDARY BACKUP · MANUAL PASTE", 10.5f, TEXT_MUTED);
        backupHdr.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        sheet.addView(backupHdr);
        sheet.addView(space(activity, 6));

        // Mode toggle: Browser Cookie vs Bearer API Token
        LinearLayout modeRow = new LinearLayout(activity);
        Button cookieTab = pillBtn(activity, "Browser Cookie", 0xFF182227, TEXT_PRIMARY, ACCENT_MINT);
        Button bearerTab = pillBtn(activity, "Bearer / API Token", 0xFF12181C, TEXT_MUTED, BORDER_SUBTLE);
        LinearLayout.LayoutParams tabLp1 = new LinearLayout.LayoutParams(0, dp(activity, 36), 1f);
        tabLp1.rightMargin = dp(activity, 6);
        modeRow.addView(cookieTab, tabLp1);
        modeRow.addView(bearerTab, new LinearLayout.LayoutParams(0, dp(activity, 36), 1f));
        sheet.addView(modeRow);
        sheet.addView(space(activity, 10));

        // Step 2: Verification URL
        sheet.addView(label(activity, "Verification Endpoint (Real Live Check)", 11f, TEXT_MUTED));
        sheet.addView(space(activity, 4));
        EditText verifyInput = darkInput(activity, ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMode[0])
                ? "https://dash.cloudflare.com/api/v4/user"
                : "https://api.groq.com/openai/v1/models");
        verifyInput.setText(ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMode[0])
                ? defaultCookieVerify : defaultBearerVerify);
        sheet.addView(verifyInput);
        sheet.addView(space(activity, 10));

        Runnable refreshTabs = () -> {
            boolean isCookie = ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMode[0]);
            cookieTab.setBackground(box(activity, isCookie ? 0xFF123029 : 0xFF12181C, 10, isCookie ? ACCENT_MINT : BORDER_SUBTLE));
            cookieTab.setTextColor(isCookie ? ACCENT_MINT : TEXT_MUTED);
            bearerTab.setBackground(box(activity, !isCookie ? 0xFF123029 : 0xFF12181C, 10, !isCookie ? ACCENT_MINT : BORDER_SUBTLE));
            bearerTab.setTextColor(!isCookie ? ACCENT_MINT : TEXT_MUTED);
        };
        refreshTabs.run();

        cookieTab.setOnClickListener(v -> {
            verifyMode[0] = ProviderTemplateRegistry.VERIFY_COOKIE_SESSION;
            verifyInput.setText(defaultCookieVerify);
            refreshTabs.run();
        });
        bearerTab.setOnClickListener(v -> {
            verifyMode[0] = ProviderTemplateRegistry.VERIFY_BEARER_API;
            if (!defaultBearerVerify.isEmpty()) verifyInput.setText(defaultBearerVerify);
            refreshTabs.run();
        });

        // Step 3: Masked cookie / session token input (line breaks stripped on submit)
        LinearLayout cookieLabelRow = new LinearLayout(activity);
        cookieLabelRow.setGravity(Gravity.CENTER_VERTICAL);
        cookieLabelRow.addView(label(activity, "Paste Auth Cookie Header or Token", 11f, TEXT_MUTED),
                new LinearLayout.LayoutParams(0, -2, 1f));
        final boolean[] visible = {false};
        TextView toggleVis = label(activity, "Show", 11f, ACCENT_MINT);
        toggleVis.setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 4), dp(activity, 2));
        cookieLabelRow.addView(toggleVis);
        sheet.addView(cookieLabelRow);
        sheet.addView(space(activity, 4));

        EditText cookieInput = darkInput(activity, "session=...; cf_clearance=...  or gsk_... / Bearer token");
        cookieInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        cookieInput.setSingleLine(false);
        cookieInput.setMaxLines(4);
        toggleVis.setOnClickListener(v -> {
            visible[0] = !visible[0];
            cookieInput.setInputType(visible[0]
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            cookieInput.setSelection(cookieInput.getText().length());
            toggleVis.setText(visible[0] ? "Hide" : "Show");
        });
        sheet.addView(cookieInput);
        sheet.addView(space(activity, 10));

        // Explicit risk acknowledgement checkbox
        CheckBox ack = new CheckBox(activity);
        ack.setText("I understand leaked cookies can grant account access. Encrypt & keep only on my device.");
        ack.setTextColor(TEXT_PRIMARY);
        ack.setTextSize(11.5f);
        sheet.addView(ack);
        sheet.addView(space(activity, 8));

        // Live status output
        TextView status = label(activity, "", 11.5f, TEXT_MUTED);
        status.setTypeface(Typeface.MONOSPACE);
        status.setPadding(0, dp(activity, 4), 0, dp(activity, 10));
        sheet.addView(status);

        // Verify & Connect button (disabled until checkbox ticked)
        Button verifyBtn = pillBtn(activity, "Verify Live & Connect Encrypted", 0xFF182227, ACCENT_MINT, ACCENT_MINT);
        verifyBtn.setEnabled(false);
        verifyBtn.setAlpha(0.45f);
        ack.setOnCheckedChangeListener((b, checked) -> {
            verifyBtn.setEnabled(checked);
            verifyBtn.setAlpha(checked ? 1f : 0.45f);
        });
        verifyBtn.setOnClickListener(v -> {
            String vUrl = verifyInput.getText().toString().trim();
            String mode = verifyMode[0];
            if (ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(mode) && isBearerOnlyApiUrl(vUrl)) {
                status.setTextColor(BORDER_WARN);
                status.setText("✗ This API endpoint is Bearer-only and rejects browser cookies (HTTP 401). Copy your API key and switch to Bearer / API Token.");
                return;
            }
            String clean = sanitizeCredential(cookieInput.getText().toString());
            if (clean == null) {
                status.setTextColor(BORDER_WARN);
                status.setText("✗ Invalid cookie/token (empty or shorter than 8 characters).");
                return;
            }
            boolean optInMirror = mirrorCb.isChecked();
            verifyBtn.setEnabled(false);
            status.setTextColor(TEXT_MUTED);
            status.setText("Verifying live (" + mode + ", no redirects accepted)…");
            final String vJsonKey = tmpl != null ? tmpl.verifyJsonKey : "";
            final String vHtmlMarker = tmpl != null ? tmpl.verifyHtmlMarker : "";
            new Thread(() -> {
                VerifyResult res = verifyLive(vUrl, clean, mode, vJsonKey, vHtmlMarker);
                activity.runOnUiThread(() -> {
                    if (!res.ok) {
                        verifyBtn.setEnabled(ack.isChecked());
                        status.setTextColor(BORDER_WARN);
                        status.setText("✗ " + res.message);
                        return;
                    }
                    try {
                        saveEncryptedConnection(activity, targetId, displayTitle, apiBaseUrl, vUrl, clean, mode, optInMirror);
                        status.setTextColor(ACCENT_MINT);
                        status.setText("✓ " + res.message + " Saved in Android Keystore.");
                        cookieInput.setText("");
                        Toast.makeText(activity, displayTitle + " verified & connected encrypted", Toast.LENGTH_SHORT).show();
                        if (onConnected != null) onConnected.run();
                        dialog.dismiss();
                    } catch (SecurityException se) {
                        verifyBtn.setEnabled(ack.isChecked());
                        status.setTextColor(BORDER_WARN);
                        status.setText("✗ Keystore encryption unavailable (fail-closed): " + se.getMessage());
                    }
                });
            }, "ocean-cookie-verify").start();
        });
        sheet.addView(verifyBtn, new LinearLayout.LayoutParams(-1, dp(activity, 46)));
        sheet.addView(space(activity, 8));

        LinearLayout bottomRow = new LinearLayout(activity);
        if (hasStoredSession(activity, targetId)) {
            Button wipe = pillBtn(activity, "Wipe Saved Session", BG_WARN, TEXT_WARN, BORDER_WARN);
            wipe.setOnClickListener(v -> {
                revoke(activity, targetId);
                Toast.makeText(activity, "Encrypted session wiped from device", Toast.LENGTH_SHORT).show();
                if (onConnected != null) onConnected.run();
                dialog.dismiss();
            });
            LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, dp(activity, 40), 1f);
            wp.rightMargin = dp(activity, 8);
            bottomRow.addView(wipe, wp);
        }
        Button cancel = pillBtn(activity, "Cancel", 0xFF182227, TEXT_PRIMARY, BORDER_SUBTLE);
        cancel.setOnClickListener(v -> dialog.dismiss());
        bottomRow.addView(cancel, new LinearLayout.LayoutParams(0, dp(activity, 40), 1f));
        sheet.addView(bottomRow);

        scroll.addView(sheet);
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    /**
     * Encrypts the verified session credential into Android Keystore AES-256-GCM CredentialVault,
     * registers ProviderConnection(CONNECTED), optionally mirrors the encrypted envelope to ~/auth.json,
     * and notifies OceanMcpHostService to refresh exposed MCP tools.
     */
    public static void saveEncryptedConnection(@NonNull Context ctx,
                                               @NonNull String targetId,
                                               @NonNull String title,
                                               @Nullable String apiBaseUrl,
                                               @Nullable String verifyUrl,
                                               @NonNull String cleanCred,
                                               @NonNull String verifyMethod,
                                               boolean optInAuthJsonMirror) {
        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore master key unavailable.");
        }
        String id = safeId(targetId);
        String ref = vaultRefKey(id);
        vault.store(ref, cleanCred);

        boolean isCookie = ProviderTemplateRegistry.VERIFY_COOKIE_SESSION.equals(verifyMethod);
        String kindLabel = isCookie ? "WebView Session Cookie" : "Verified Bearer Token";
        CredentialRecord rec = new CredentialRecord(
                id,
                isCookie ? "webview_session" : "bearer_session",
                cleanCred,
                null,
                null,
                0L,
                Collections.singletonList(isCookie ? "session:cookie" : "session:bearer"),
                null,
                null,
                title + " (" + kindLabel + ")",
                "Encrypted On-Device Session",
                System.currentTimeMillis(),
                System.currentTimeMillis(),
                1L
        );
        vault.storeRecord(rec);

        ProviderDescriptor desc = ProviderRegistry.find(id);
        ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(app, id);
        String baseUrl = (apiBaseUrl != null && !apiBaseUrl.trim().isEmpty())
                ? apiBaseUrl.trim()
                : (desc != null && desc.defaultBaseUrl != null ? desc.defaultBaseUrl
                : (tmpl != null && !tmpl.apiBaseUrl.isEmpty() ? tmpl.apiBaseUrl : (verifyUrl == null ? "" : verifyUrl)));
        String model = desc != null ? desc.defaultModel : "";
        AuthStrategy strategy = isCookie ? AuthStrategy.CUSTOM_ENDPOINT : AuthStrategy.API_KEY;
        ProviderConnection conn = new ProviderConnection(
                UUID.randomUUID().toString(),
                id,
                title + " (" + kindLabel + ")",
                strategy,
                ConnectionStatus.CONNECTED,
                baseUrl,
                model,
                ref,
                null,
                Collections.singletonList(isCookie ? "session:cookie" : "session:bearer"),
                null,
                QuotaSnapshot.unknown("Encrypted on-device session · " + verifyMethod, isCookie ? "webview-cookie" : "bearer-verified"),
                null,
                System.currentTimeMillis()
        );
        new ProviderConnectionStore(app).save(conn);
        OceanAuthJsonStore.setCookieMirrorEnabled(app, optInAuthJsonMirror);
        new OceanAuthJsonStore(app).sync();
        OceanMcpHostService.notifyToolsChanged();
    }

    private static String nonEmpty(@Nullable String first, String fallback) {
        return (first != null && !first.trim().isEmpty()) ? first.trim() : (fallback == null ? "" : fallback);
    }

    private static String safeId(String raw) {
        if (raw == null) return "custom";
        return raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
    }

    private static String readLimited(InputStream in, int maxBytes) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[2048];
            int total = 0, n;
            while ((n = br.read(buf)) >= 0 && total < maxBytes) {
                sb.append(buf, 0, Math.min(n, maxBytes - total));
                total += n;
            }
        }
        return sb.toString();
    }

    private static EditText darkInput(Context ctx, String hint) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setHintTextColor(0xFF56656E);
        e.setTextColor(TEXT_PRIMARY);
        e.setTextSize(12f);
        e.setTypeface(Typeface.MONOSPACE);
        e.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        e.setBackground(box(ctx, BG_INPUT, 10, BORDER_SUBTLE));
        return e;
    }

    private static Button pillBtn(Context ctx, String text, int fill, int textColor, int stroke) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextColor(textColor);
        b.setBackground(box(ctx, fill, 12, stroke));
        return b;
    }

    private static TextView label(Context ctx, String text, float sizeSp, int color) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        return t;
    }

    private static GradientDrawable box(Context ctx, int fill, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(ctx, radiusDp));
        if (stroke != 0) g.setStroke(dp(ctx, 1), stroke);
        return g;
    }

    private static View space(Context ctx, int hDp) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(ctx, hDp)));
        return v;
    }

    private static int dp(Context ctx, int n) {
        return Math.round(n * ctx.getResources().getDisplayMetrics().density);
    }
}
