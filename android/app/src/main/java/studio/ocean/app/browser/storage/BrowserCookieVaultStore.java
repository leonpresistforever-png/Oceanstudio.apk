package studio.ocean.app.browser.storage;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.auth.OceanAuthJsonStore;
import studio.ocean.app.providers.state.CredentialVault;

/**
 * Toggleable, strictly local encrypted Browser Cookie & OAuth Session Saver.
 *
 * Privacy & security contract:
 *  - Defaults to OFF (cookie_saver_enabled = false) until user explicitly turns it on
 *    and accepts the local-only encryption notice.
 *  - Metadata index in SharedPreferences NEVER stores raw cookie values, client secrets,
 *    or session JSON payloads — only normalized domain/origin, login URL, post-login URL,
 *    cookie count, cookie NAMES (no values), boolean flags, timestamps, and opaque vault refs.
 *  - Raw cookies and optional OAuth client_id / client_secret / session JSON captured while
 *    the toggle is ON are sealed strictly inside Android Keystore AES-256-GCM CredentialVault
 *    (fail-closed SecurityException if Keystore is unavailable).
 *  - Turning Cookie Saver OFF immediately stops all new captures and rotations while keeping
 *    already-saved entries encrypted until the user deletes them or wipes all.
 */
public final class BrowserCookieVaultStore {

    public static final String PREFS_NAME = "ocean_cookie_saver_prefs";
    public static final String KEY_ENABLED = "cookie_saver_enabled";
    public static final String KEY_NOTICE_ACCEPTED = "cookie_saver_notice_accepted";
    private static final String KEY_INDEX_JSON = "saved_sessions_index_json";
    private static final String VAULT_COOKIE_PREFIX = "browser_saved_cookie_";
    private static final String VAULT_OAUTH_PREFIX = "browser_saved_oauth_";

    private static final Set<String> TRACKING_COOKIE_EXACT = new HashSet<>(Arrays.asList(
            "_ga", "_gid", "_gat", "_fbp", "_fbc", "_gcl_au", "_gcl_aw", "_gcl_dc",
            "__cf_bm", "_cfuvid", "cf_ob_info", "cf_use_ob",
            "optanonconsent", "optanonalertboxclosed", "cookieconsent_status",
            "hubspotutk", "__hssc", "__hssrc", "__hstc", "_clck", "_clsk",
            "did", "did_compat", "nid", "aec", "socc", "consent", "1p_jar",
            "__secure-rollout_token", "ysc", "visitor_info1_live", "pref",
            "__zlcmid", "mp_mixpanel__c", "ajs_anonymous_id", "ajs_user_id",
            "locale", "tz", "theme", "color_mode", "dark_mode"
    ));

    private static final String[] TRACKING_COOKIE_PREFIXES = {
            "_ga_", "_gat_", "__utm", "intercom-", "ajs_", "mp_", "ph_", "_hj", "hj",
            "amplitude_", "cookieconsent", "_pk_", "sbjs_", "tt_", "_tt_"
    };

    private static final String[] SESSION_COOKIE_MARKERS = {
            "session", "sess", "sid", "auth", "token", "jwt", "login", "user", "account",
            "access", "refresh", "csrf", "xsrf", "roblosecurity", "cf_clearance",
            "cf_authorization", "vercel", "gh_sess", "user_session", "logged_in",
            "connect.sid", "phpsessid", "jsessionid", "aspsessionid", "sb-", "clerk",
            "next-auth", "okta", "oidc", "sso", "api_key", "apikey", "bearer",
            "id_token", "sessionid", "csrftoken", "auth_token", "authorization",
            "__secure-next-auth", "__host-next-auth", "__session", "dotcom_user",
            "__cf_effload", "wos-session", "supabase", "appwrite", "kinde", "stytch"
    };

    public static final class SavedEntry {
        public final String id;
        public final String origin;
        public final String domain;
        public final String loginUrl;
        public final String currentUrl;
        public final long capturedAtMs;
        public final int cookieCount;
        public final List<String> cookieNames;
        public final boolean hasOAuthMeta;
        public final boolean hasSessionJson;
        public final boolean hasClientId;
        public final boolean hasClientSecret;
        public final boolean hasAuthToken;
        public final boolean hasRedirectUri;
        public final boolean hasEndpoints;
        public final boolean hasCsrf;
        public final String vaultRef;
        public final String oauthMetaRef;

        public SavedEntry(@NonNull String id,
                          @NonNull String origin,
                          @NonNull String domain,
                          @NonNull String loginUrl,
                          @NonNull String currentUrl,
                          long capturedAtMs,
                          int cookieCount,
                          @NonNull List<String> cookieNames,
                          boolean hasOAuthMeta,
                          boolean hasSessionJson,
                          @NonNull String vaultRef,
                          @NonNull String oauthMetaRef) {
            this(id, origin, domain, loginUrl, currentUrl, capturedAtMs, cookieCount, cookieNames,
                    hasOAuthMeta, hasSessionJson, hasOAuthMeta, false, false, false, false, false, vaultRef, oauthMetaRef);
        }

        public SavedEntry(@NonNull String id,
                          @NonNull String origin,
                          @NonNull String domain,
                          @NonNull String loginUrl,
                          @NonNull String currentUrl,
                          long capturedAtMs,
                          int cookieCount,
                          @NonNull List<String> cookieNames,
                          boolean hasOAuthMeta,
                          boolean hasSessionJson,
                          boolean hasClientId,
                          boolean hasClientSecret,
                          boolean hasAuthToken,
                          boolean hasRedirectUri,
                          boolean hasEndpoints,
                          boolean hasCsrf,
                          @NonNull String vaultRef,
                          @NonNull String oauthMetaRef) {
            this.id = id;
            this.origin = origin;
            this.domain = domain;
            this.loginUrl = loginUrl;
            this.currentUrl = currentUrl;
            this.capturedAtMs = capturedAtMs;
            this.cookieCount = cookieCount;
            this.cookieNames = Collections.unmodifiableList(new ArrayList<>(cookieNames));
            this.hasOAuthMeta = hasOAuthMeta;
            this.hasSessionJson = hasSessionJson;
            this.hasClientId = hasClientId;
            this.hasClientSecret = hasClientSecret;
            this.hasAuthToken = hasAuthToken;
            this.hasRedirectUri = hasRedirectUri;
            this.hasEndpoints = hasEndpoints;
            this.hasCsrf = hasCsrf;
            this.vaultRef = vaultRef;
            this.oauthMetaRef = oauthMetaRef;
        }

        public String sealedFieldsSummary() {
            List<String> parts = new ArrayList<>();
            if (cookieCount > 0) parts.add("Cookies (" + cookieCount + ")");
            if (hasClientId) parts.add("Client ID ✓");
            if (hasClientSecret) parts.add("Client Secret ✓");
            if (hasAuthToken) parts.add("Auth Token ✓");
            if (hasRedirectUri) parts.add("Redirect URI ✓");
            if (hasEndpoints) parts.add("Endpoints ✓");
            if (hasCsrf) parts.add("CSRF ✓");
            if (hasSessionJson) parts.add("Session JSON ✓");
            if (parts.isEmpty()) return "Metadata only";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append(parts.get(i));
            }
            return sb.toString();
        }

        public JSONObject toMetadataJson() throws Exception {
            JSONArray namesArr = new JSONArray();
            for (String n : cookieNames) namesArr.put(n);
            return new JSONObject()
                    .put("id", id)
                    .put("origin", origin)
                    .put("domain", domain)
                    .put("login_url", loginUrl)
                    .put("current_url", currentUrl)
                    .put("captured_at_ms", capturedAtMs)
                    .put("cookie_count", cookieCount)
                    .put("cookie_names", namesArr)
                    .put("has_oauth_meta", hasOAuthMeta)
                    .put("has_session_json", hasSessionJson)
                    .put("has_client_id", hasClientId)
                    .put("has_client_secret", hasClientSecret)
                    .put("has_auth_token", hasAuthToken)
                    .put("has_redirect_uri", hasRedirectUri)
                    .put("has_endpoints", hasEndpoints)
                    .put("has_csrf", hasCsrf)
                    .put("vault_ref", vaultRef)
                    .put("oauth_meta_ref", oauthMetaRef);
        }

        @Nullable
        public static SavedEntry fromMetadataJson(@Nullable JSONObject o) {
            if (o == null) return null;
            String id = o.optString("id", "").trim();
            String domain = o.optString("domain", "").trim();
            if (id.isEmpty() || domain.isEmpty()) return null;
            List<String> names = new ArrayList<>();
            JSONArray arr = o.optJSONArray("cookie_names");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String n = arr.optString(i, "").trim();
                    if (!n.isEmpty()) names.add(n);
                }
            }
            boolean hasOAuth = o.optBoolean("has_oauth_meta", false);
            return new SavedEntry(
                    id,
                    o.optString("origin", "https://" + domain),
                    domain,
                    o.optString("login_url", ""),
                    o.optString("current_url", ""),
                    o.optLong("captured_at_ms", 0L),
                    o.optInt("cookie_count", names.size()),
                    names,
                    hasOAuth,
                    o.optBoolean("has_session_json", false),
                    o.optBoolean("has_client_id", hasOAuth),
                    o.optBoolean("has_client_secret", false),
                    o.optBoolean("has_auth_token", false),
                    o.optBoolean("has_redirect_uri", false),
                    o.optBoolean("has_endpoints", false),
                    o.optBoolean("has_csrf", false),
                    o.optString("vault_ref", VAULT_COOKIE_PREFIX + id),
                    o.optString("oauth_meta_ref", VAULT_OAUTH_PREFIX + id)
            );
        }

        public String displayServiceName() {
            String d = domain.toLowerCase(Locale.ROOT);
            if (d.startsWith("www.")) d = d.substring(4);
            if (d.endsWith("cloudflare.com")) return "Cloudflare";
            if (d.endsWith("vercel.com")) return "Vercel";
            if (d.endsWith("roblox.com")) return "Roblox";
            if (d.endsWith("github.com")) return "GitHub";
            if (d.endsWith("groq.com")) return "Groq";
            if (d.endsWith("mistral.ai")) return "Mistral AI";
            if (d.endsWith("chatgpt.com") || d.endsWith("openai.com")) return "OpenAI";
            if (d.endsWith("claude.ai") || d.endsWith("anthropic.com")) return "Anthropic";
            String base = d.contains(".") ? d.substring(0, d.lastIndexOf('.')) : d;
            String[] parts = base.replace('-', '.').replace('_', '.').split("\\.");
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (p.isEmpty()) continue;
                if (sb.length() > 0) sb.append(' ');
                sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
            }
            return sb.length() > 0 ? sb.toString() : domain;
        }
    }

    public static final class SaveResult {
        public final boolean saved;
        public final boolean rotated;
        @Nullable public final SavedEntry entry;

        public SaveResult(boolean saved, boolean rotated, @Nullable SavedEntry entry) {
            this.saved = saved;
            this.rotated = rotated;
            this.entry = entry;
        }
    }

    private BrowserCookieVaultStore() {}

    public static boolean isEnabled(@NonNull Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, false);
    }

    public static boolean isNoticeAccepted(@NonNull Context ctx) {
        return prefs(ctx).getBoolean(KEY_NOTICE_ACCEPTED, false);
    }

    public static void setEnabled(@NonNull Context ctx, boolean enabled) {
        SharedPreferences.Editor ed = prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled);
        if (enabled) ed.putBoolean(KEY_NOTICE_ACCEPTED, true);
        ed.apply();
    }

    private static SharedPreferences prefs(@NonNull Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static List<SavedEntry> listAll(@NonNull Context ctx) {
        List<SavedEntry> out = new ArrayList<>();
        try {
            String raw = prefs(ctx).getString(KEY_INDEX_JSON, "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                SavedEntry e = SavedEntry.fromMetadataJson(arr.optJSONObject(i));
                if (e != null) out.add(e);
            }
        } catch (Throwable ignored) {}
        out.sort((a, b) -> Long.compare(b.capturedAtMs, a.capturedAtMs));
        return out;
    }

    @Nullable
    public static SavedEntry findById(@NonNull Context ctx, @Nullable String id) {
        if (id == null || id.trim().isEmpty()) return null;
        String target = safeId(id);
        for (SavedEntry e : listAll(ctx)) {
            if (e.id.equals(target)) return e;
        }
        return null;
    }

    @Nullable
    public static SavedEntry findByDomainOrHost(@NonNull Context ctx, @Nullable String urlOrHost) {
        String host = normalizeDomain(urlOrHost);
        if (host.isEmpty()) return null;
        List<SavedEntry> all = listAll(ctx);
        for (SavedEntry e : all) {
            if (e.domain.equalsIgnoreCase(host)) return e;
        }
        for (SavedEntry e : all) {
            if (hostsMatch(e.domain, host)) return e;
        }
        return null;
    }

    @Nullable
    public static SavedEntry findMatching(@NonNull Context ctx,
                                          @Nullable ProviderTemplateRegistry.Template tmpl,
                                          @Nullable String fallbackUrl) {
        List<String> candidates = new ArrayList<>();
        if (tmpl != null) {
            if (!tmpl.loginUrl.isEmpty()) candidates.add(tmpl.loginUrl);
            if (!tmpl.cookieApiBaseUrl.isEmpty()) candidates.add(tmpl.cookieApiBaseUrl);
            if (!tmpl.verifyUrlCookie.isEmpty()) candidates.add(tmpl.verifyUrlCookie);
            if (!tmpl.apiBaseUrl.isEmpty()) candidates.add(tmpl.apiBaseUrl);
        }
        if (fallbackUrl != null && !fallbackUrl.trim().isEmpty()) {
            candidates.add(fallbackUrl);
        }
        List<SavedEntry> all = listAll(ctx);
        for (String c : candidates) {
            String host = normalizeDomain(c);
            if (host.isEmpty()) continue;
            for (SavedEntry e : all) {
                if (e.domain.equalsIgnoreCase(host)) return e;
            }
            for (SavedEntry e : all) {
                if (hostsMatch(e.domain, host)) return e;
            }
        }
        return null;
    }

    /**
     * Captures or updates (on cookie rotation / new OAuth meta) an encrypted browser session.
     * Refuses unconditionally when Cookie Saver toggle is OFF.
     * Throws SecurityException if Android Keystore is unavailable (fail closed).
     */
    @NonNull
    public static SaveResult saveOrRotate(@NonNull Context ctx,
                                          @Nullable String rawOriginOrUrl,
                                          @Nullable String loginUrl,
                                          @Nullable String currentUrl,
                                          @Nullable String rawCookieHeader,
                                          @Nullable String oauthMetaJson,
                                          boolean fromAuthTransition) {
        if (!isEnabled(ctx)) {
            return new SaveResult(false, false, null);
        }
        String origin = extractOrigin(currentUrl != null && !currentUrl.isEmpty() ? currentUrl : rawOriginOrUrl);
        String domain = normalizeDomain(!origin.isEmpty() ? origin : rawOriginOrUrl);
        if (domain.isEmpty()) {
            return new SaveResult(false, false, null);
        }

        String normalizedCookie = normalizeCookieHeader(rawCookieHeader);
        boolean hasCookie = normalizedCookie != null && hasLikelySessionCookie(normalizedCookie, fromAuthTransition);
        String cleanOAuth = (oauthMetaJson != null && !oauthMetaJson.trim().isEmpty()) ? oauthMetaJson.trim() : null;

        if (!hasCookie && cleanOAuth == null) {
            return new SaveResult(false, false, null);
        }

        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore unavailable; refusing to save browser session.");
        }

        String id = safeId(domain);
        String cookieRef = VAULT_COOKIE_PREFIX + id;
        String oauthRef = VAULT_OAUTH_PREFIX + id;
        SavedEntry existing = findById(app, id);

        boolean rotated = false;
        boolean changed = false;

        if (hasCookie) {
            String prevCookie = existing != null ? vault.retrieve(cookieRef) : null;
            if (prevCookie == null || isCookieRotation(prevCookie, normalizedCookie)) {
                vault.store(cookieRef, normalizedCookie);
                rotated = (prevCookie != null);
                changed = true;
            }
        }

        boolean hasOAuthMeta = existing != null && existing.hasOAuthMeta;
        boolean hasSessionJson = existing != null && existing.hasSessionJson;
        boolean hasClientId = existing != null && existing.hasClientId;
        boolean hasClientSecret = existing != null && existing.hasClientSecret;
        boolean hasAuthToken = existing != null && existing.hasAuthToken;
        boolean hasRedirectUri = existing != null && existing.hasRedirectUri;
        boolean hasEndpoints = existing != null && existing.hasEndpoints;
        boolean hasCsrf = existing != null && existing.hasCsrf;
        if (cleanOAuth != null) {
            String prevOAuth = existing != null ? vault.retrieve(oauthRef) : null;
            String mergedOAuth = mergeOAuthMeta(prevOAuth, cleanOAuth);
            if (mergedOAuth != null && (prevOAuth == null || !mergedOAuth.equals(prevOAuth))) {
                vault.store(oauthRef, mergedOAuth);
                changed = true;
                try {
                    JSONObject mo = new JSONObject(mergedOAuth);
                    hasClientId = !mo.optString("client_id", "").isEmpty();
                    hasClientSecret = !mo.optString("client_secret", "").isEmpty();
                    hasAuthToken = !mo.optString("access_token", "").isEmpty()
                            || !mo.optString("id_token", "").isEmpty()
                            || !mo.optString("authorization", "").isEmpty()
                            || !mo.optString("refresh_token", "").isEmpty();
                    hasRedirectUri = !mo.optString("redirect_uri", "").isEmpty();
                    hasEndpoints = !mo.optString("authorize_url", "").isEmpty()
                            || !mo.optString("token_url", "").isEmpty();
                    hasCsrf = !mo.optString("csrf_token", "").isEmpty();
                    hasOAuthMeta = hasClientId || hasClientSecret || hasAuthToken || hasEndpoints;
                    hasSessionJson = !mo.optString("session_json", "").isEmpty();
                } catch (Throwable ignored) {}
            }
        }

        if (!changed && existing != null) {
            return new SaveResult(false, false, existing);
        }

        String chosenLoginUrl = (loginUrl != null && !loginUrl.trim().isEmpty())
                ? loginUrl.trim()
                : (existing != null && !existing.loginUrl.isEmpty() ? existing.loginUrl : origin);
        String chosenCurrentUrl = (currentUrl != null && !currentUrl.trim().isEmpty())
                ? currentUrl.trim()
                : (existing != null && !existing.currentUrl.isEmpty() ? existing.currentUrl : origin);
        List<String> cookieNames = hasCookie
                ? extractCookieNames(normalizedCookie)
                : (existing != null ? existing.cookieNames : Collections.emptyList());

        SavedEntry updated = new SavedEntry(
                id,
                origin.isEmpty() ? ("https://" + domain) : origin,
                domain,
                chosenLoginUrl,
                chosenCurrentUrl,
                System.currentTimeMillis(),
                cookieNames.size(),
                cookieNames,
                hasOAuthMeta,
                hasSessionJson,
                hasClientId,
                hasClientSecret,
                hasAuthToken,
                hasRedirectUri,
                hasEndpoints,
                hasCsrf,
                cookieRef,
                oauthRef
        );

        saveIndexEntry(app, updated);
        if (OceanAuthJsonStore.isCookieMirrorEnabled(app)) {
            new OceanAuthJsonStore(app).sync();
        }
        return new SaveResult(true, rotated, updated);
    }

    /**
     * Allows the user to attach or update OAuth client_id, client_secret, bearer token,
     * authorize_url, token_url, redirect_uri, or scope directly inside Manage Saved Sessions,
     * strictly sealed in Android Keystore AES-256-GCM CredentialVault.
     */
    public static boolean updateOAuthMeta(@NonNull Context ctx, @NonNull String entryId, @NonNull JSONObject incoming) {
        Context app = ctx.getApplicationContext();
        SavedEntry existing = findById(app, entryId);
        if (existing == null) return false;
        CredentialVault vault = new CredentialVault(app);
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore unavailable; refusing to save OAuth credentials.");
        }
        String prev = vault.retrieve(existing.oauthMetaRef);
        String merged = mergeOAuthMeta(prev, incoming.toString());
        if (merged == null || merged.trim().isEmpty()) return false;
        vault.store(existing.oauthMetaRef, merged);
        boolean hasClientId = existing.hasClientId;
        boolean hasClientSecret = existing.hasClientSecret;
        boolean hasAuthToken = existing.hasAuthToken;
        boolean hasRedirectUri = existing.hasRedirectUri;
        boolean hasEndpoints = existing.hasEndpoints;
        boolean hasCsrf = existing.hasCsrf;
        boolean hasSessionJson = existing.hasSessionJson;
        try {
            JSONObject mo = new JSONObject(merged);
            hasClientId = !mo.optString("client_id", "").isEmpty();
            hasClientSecret = !mo.optString("client_secret", "").isEmpty();
            hasAuthToken = !mo.optString("access_token", "").isEmpty()
                    || !mo.optString("id_token", "").isEmpty()
                    || !mo.optString("authorization", "").isEmpty()
                    || !mo.optString("refresh_token", "").isEmpty();
            hasRedirectUri = !mo.optString("redirect_uri", "").isEmpty();
            hasEndpoints = !mo.optString("authorize_url", "").isEmpty()
                    || !mo.optString("token_url", "").isEmpty();
            hasCsrf = !mo.optString("csrf_token", "").isEmpty();
            hasSessionJson = !mo.optString("session_json", "").isEmpty();
        } catch (Throwable ignored) {}
        SavedEntry updated = new SavedEntry(
                existing.id, existing.origin, existing.domain, existing.loginUrl, existing.currentUrl,
                System.currentTimeMillis(), existing.cookieCount, existing.cookieNames,
                hasClientId || hasClientSecret || hasAuthToken || hasEndpoints,
                hasSessionJson, hasClientId, hasClientSecret, hasAuthToken, hasRedirectUri,
                hasEndpoints, hasCsrf, existing.vaultRef, existing.oauthMetaRef
        );
        saveIndexEntry(app, updated);
        if (OceanAuthJsonStore.isCookieMirrorEnabled(app)) {
            new OceanAuthJsonStore(app).sync();
        }
        return true;
    }

    @Nullable
    public static String getDecryptedCookie(@NonNull Context ctx, @Nullable String entryId) {
        if (entryId == null || entryId.trim().isEmpty()) return null;
        return new CredentialVault(ctx.getApplicationContext()).retrieve(VAULT_COOKIE_PREFIX + safeId(entryId));
    }

    @Nullable
    public static String getDecryptedOAuthMeta(@NonNull Context ctx, @Nullable String entryId) {
        if (entryId == null || entryId.trim().isEmpty()) return null;
        return new CredentialVault(ctx.getApplicationContext()).retrieve(VAULT_OAUTH_PREFIX + safeId(entryId));
    }

    public static void delete(@NonNull Context ctx, @NonNull String entryId) {
        Context app = ctx.getApplicationContext();
        String id = safeId(entryId);
        CredentialVault vault = new CredentialVault(app);
        vault.delete(VAULT_COOKIE_PREFIX + id);
        vault.delete(VAULT_OAUTH_PREFIX + id);

        List<SavedEntry> all = listAll(app);
        JSONArray arr = new JSONArray();
        try {
            for (SavedEntry e : all) {
                if (!e.id.equals(id)) arr.put(e.toMetadataJson());
            }
        } catch (Throwable ignored) {}
        prefs(app).edit().putString(KEY_INDEX_JSON, arr.toString()).apply();
    }

    public static void wipeAll(@NonNull Context ctx) {
        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        for (SavedEntry e : listAll(app)) {
            vault.delete(e.vaultRef);
            vault.delete(e.oauthMetaRef);
        }
        prefs(app).edit().putString(KEY_INDEX_JSON, "[]").apply();
    }

    private static void saveIndexEntry(@NonNull Context app, @NonNull SavedEntry entry) {
        List<SavedEntry> all = listAll(app);
        JSONArray arr = new JSONArray();
        try {
            arr.put(entry.toMetadataJson());
            for (SavedEntry e : all) {
                if (!e.id.equals(entry.id)) {
                    arr.put(e.toMetadataJson());
                }
            }
        } catch (Throwable ignored) {}
        prefs(app).edit().putString(KEY_INDEX_JSON, arr.toString()).apply();
    }

    // ------------------------------------------------------------------
    // Pure JVM-testable session detection, rotation & OAuth meta helpers
    // ------------------------------------------------------------------

    public static boolean hasLikelySessionCookie(@Nullable String cookieHeader) {
        return hasLikelySessionCookie(cookieHeader, false);
    }

    public static boolean hasLikelySessionCookie(@Nullable String cookieHeader, boolean fromAuthTransition) {
        Map<String, String> jar = parseCookieMap(cookieHeader);
        if (jar.isEmpty()) return false;

        int nonTrackingCount = 0;
        for (Map.Entry<String, String> e : jar.entrySet()) {
            String rawName = e.getKey().trim();
            String name = rawName.toLowerCase(Locale.ROOT);
            String val = e.getValue().trim();
            if (name.isEmpty() || val.isEmpty() || val.length() < 4) continue;
            if (isTrackingCookieName(name)) continue;

            nonTrackingCount++;
            for (String marker : SESSION_COOKIE_MARKERS) {
                if (name.equals(marker) || name.contains(marker)) {
                    return true;
                }
            }
            if (fromAuthTransition && val.length() >= 16) {
                return true;
            }
        }
        return false;
    }

    public static boolean isTrackingCookieName(@Nullable String name) {
        if (name == null || name.isEmpty()) return true;
        String lower = name.toLowerCase(Locale.ROOT).trim();
        if (TRACKING_COOKIE_EXACT.contains(lower)) return true;
        for (String p : TRACKING_COOKIE_PREFIXES) {
            if (lower.startsWith(p)) return true;
        }
        return false;
    }

    @Nullable
    public static String normalizeCookieHeader(@Nullable String raw) {
        if (raw == null || raw.indexOf('\0') >= 0) return null;
        String cleaned = raw.replaceAll("[\\r\\n]+", " ").trim();
        if (cleaned.toLowerCase(Locale.ROOT).startsWith("cookie:")) {
            cleaned = cleaned.substring(7).trim();
        }
        Map<String, String> jar = parseCookieMap(cleaned);
        if (jar.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.length() >= 8 ? sb.toString() : null;
    }

    public static List<String> extractCookieNames(@Nullable String cookieHeader) {
        Map<String, String> jar = parseCookieMap(cookieHeader);
        return new ArrayList<>(jar.keySet());
    }

    public static boolean isCookieRotation(@Nullable String prevHeader, @Nullable String nextHeader) {
        String a = canonicalSortedCookies(prevHeader);
        String b = canonicalSortedCookies(nextHeader);
        return !b.isEmpty() && !a.equals(b);
    }

    private static String canonicalSortedCookies(@Nullable String raw) {
        TreeMap<String, String> sorted = new TreeMap<>(parseCookieMap(raw));
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static Map<String, String> parseCookieMap(@Nullable String raw) {
        Map<String, String> jar = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) return jar;
        for (String part : raw.split(";")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).trim();
            String v = p.substring(eq + 1).trim();
            if (!k.isEmpty()) jar.put(k, v);
        }
        return jar;
    }

    /**
     * Extracts OAuth client_id, client_secret, auth tokens, endpoints, scope, and redirect_uri
     * from URL query or fragment parameters. Returns null when none of those connection fields appear.
     */
    @Nullable
    public static String extractOAuthMetaFromUrl(@Nullable String url) {
        if (url == null || url.trim().isEmpty()) return null;
        try {
            URI uri = URI.create(url.trim());
            Map<String, String> params = new LinkedHashMap<>();
            collectParams(uri.getRawQuery(), params);
            collectParams(uri.getRawFragment(), params);
            String clientId = firstParam(params, "client_id", "clientId");
            String clientSecret = firstParam(params, "client_secret", "clientSecret");
            String accessToken = firstParam(params, "access_token", "accessToken");
            String idToken = firstParam(params, "id_token", "idToken");
            String refreshToken = firstParam(params, "refresh_token", "refreshToken");
            String authHeader = firstParam(params, "authorization", "auth_token");
            String redirectUri = firstParam(params, "redirect_uri", "redirectUri");
            String scope = firstParam(params, "scope");
            String authorizeUrl = firstParam(params, "authorize_url", "authorization_endpoint");
            String tokenUrl = firstParam(params, "token_url", "token_endpoint");
            if (clientId == null && clientSecret == null && accessToken == null
                    && idToken == null && refreshToken == null && authHeader == null
                    && authorizeUrl == null && tokenUrl == null) {
                return null;
            }
            JSONObject obj = new JSONObject();
            if (clientId != null) obj.put("client_id", clientId);
            if (clientSecret != null) obj.put("client_secret", clientSecret);
            if (accessToken != null) obj.put("access_token", accessToken);
            if (idToken != null) obj.put("id_token", idToken);
            if (refreshToken != null) obj.put("refresh_token", refreshToken);
            if (authHeader != null) obj.put("authorization", authHeader);
            if (redirectUri != null) obj.put("redirect_uri", redirectUri);
            if (scope != null) obj.put("scope", scope);
            if (authorizeUrl != null) obj.put("authorize_url", authorizeUrl);
            if (tokenUrl != null) obj.put("token_url", tokenUrl);
            if (authorizeUrl == null && (clientId != null || "code".equalsIgnoreCase(params.get("response_type")))) {
                String path = uri.getPath() == null ? "" : uri.getPath();
                if (path.toLowerCase(Locale.ROOT).contains("auth") || path.toLowerCase(Locale.ROOT).contains("oauth")) {
                    String origin = extractOrigin(url);
                    if (!origin.isEmpty()) obj.put("authorize_url", origin + path);
                }
            }
            return obj.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    public static String mergeOAuthMeta(@Nullable String existingJson, @Nullable String incomingJson) {
        if (incomingJson == null || incomingJson.trim().isEmpty()) return existingJson;
        try {
            JSONObject out = (existingJson != null && !existingJson.trim().isEmpty())
                    ? new JSONObject(existingJson) : new JSONObject();
            JSONObject in = new JSONObject(incomingJson);
            java.util.Iterator<String> keys = in.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = in.optString(k, "").trim();
                if (!v.isEmpty()) out.put(k, v);
            }
            return out.length() > 0 ? out.toString() : null;
        } catch (Throwable ignored) {
            return existingJson;
        }
    }

    private static void collectParams(@Nullable String raw, Map<String, String> out) {
        if (raw == null || raw.trim().isEmpty()) return;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String k = java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8").trim();
                String v = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim();
                if (!k.isEmpty() && !v.isEmpty() && !out.containsKey(k)) {
                    out.put(k, v);
                }
            } catch (Throwable ignored) {}
        }
    }

    @Nullable
    private static String firstParam(Map<String, String> map, String... keys) {
        for (String k : keys) {
            String v = map.get(k);
            if (v != null && !v.isEmpty()) return v;
        }
        return null;
    }

    public static String extractOrigin(@Nullable String url) {
        if (url == null || url.trim().isEmpty()) return "";
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            if ((!"https".equals(scheme) && !"http".equals(scheme)) || host.isEmpty()) return "";
            int port = u.getPort();
            boolean std = ("https".equals(scheme) && (port == -1 || port == 443))
                    || ("http".equals(scheme) && (port == -1 || port == 80));
            return scheme + "://" + host + (std ? "" : ":" + port);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static String normalizeDomain(@Nullable String urlOrHost) {
        if (urlOrHost == null || urlOrHost.trim().isEmpty()) return "";
        String s = urlOrHost.trim();
        try {
            URI u = URI.create(s.contains("://") ? s : "https://" + s);
            String h = u.getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static boolean hostsMatch(@Nullable String aRaw, @Nullable String bRaw) {
        String a = registrableSuffix(normalizeDomain(aRaw));
        String b = registrableSuffix(normalizeDomain(bRaw));
        return !a.isEmpty() && a.equalsIgnoreCase(b);
    }

    private static String registrableSuffix(String host) {
        if (host == null || host.isEmpty()) return "";
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("www.")) h = h.substring(4);
        String[] parts = h.split("\\.");
        if (parts.length <= 2) return h;
        // Handle common 2-level public suffixes (e.g. co.uk, com.au)
        String last2 = parts[parts.length - 2] + "." + parts[parts.length - 1];
        if (Arrays.asList("co.uk", "org.uk", "ac.uk", "com.au", "co.jp", "co.in", "com.br").contains(last2)
                && parts.length >= 3) {
            return parts[parts.length - 3] + "." + last2;
        }
        return last2;
    }

    public static String safeId(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) return "site";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
    }
}
