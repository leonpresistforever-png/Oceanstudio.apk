package studio.ocean.app.providers.auth;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;
import studio.ocean.app.mcp.OceanMcpHostService;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.model.AuthStrategy;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.model.QuotaSnapshot;
import studio.ocean.app.providers.state.CredentialRecord;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;

/**
 * Generic OAuth 2.0 Authorization Code + S256 PKCE helper for user-configured custom providers.
 * Supports:
 *  - Optional client_secret (for desktop / Electron / confidential OAuth clients) sealed strictly in CredentialVault
 *  - Bound loopback redirect (http://127.0.0.1:<port>/callback) and custom scheme (ocean://auth/callback)
 *  - Manual 'Paste Redirect URL' recovery when Android kills a loopback listener or times out
 *  - Live verification against Verify URL before marking CONNECTED
 */
public final class CustomOAuthPkceClient {

    private static final String PREF_META = "ocean_custom_oauth_meta";
    private static final String KEY_SECRET_PREFIX = "custom_oauth_secret_";
    private static final String KEY_TX_VERIFIER = "custom_oauth_pending_verifier";
    private static final String KEY_TX_STATE = "custom_oauth_pending_state";
    private static final String KEY_TX_REDIRECT = "custom_oauth_pending_redirect";
    private static final String KEY_TX_ID = "custom_oauth_pending_id";
    private static final String KEY_TX_EXPIRES = "custom_oauth_pending_expires";

    public static final class Config {
        public final String providerId;
        public final String name;
        public final String clientId;
        public final String authorizeUrl;
        public final String tokenUrl;
        public final String scopes;
        public final String apiBaseUrl;
        public final String verifyUrl;

        public Config(@NonNull String providerId,
                      @NonNull String name,
                      @NonNull String clientId,
                      @NonNull String authorizeUrl,
                      @NonNull String tokenUrl,
                      @Nullable String scopes,
                      @Nullable String apiBaseUrl,
                      @Nullable String verifyUrl) {
            this.providerId = ProviderTemplateRegistry.safeId(providerId);
            this.name = name.trim();
            this.clientId = clientId.trim();
            this.authorizeUrl = authorizeUrl.trim();
            this.tokenUrl = tokenUrl.trim();
            this.scopes = scopes == null ? "" : scopes.trim();
            this.apiBaseUrl = apiBaseUrl == null ? "" : apiBaseUrl.trim();
            this.verifyUrl = verifyUrl == null ? "" : verifyUrl.trim();
        }
    }

    public static final class PendingTx {
        public final Config config;
        public final String state;
        public final String codeVerifier;
        public final String codeChallenge;
        public final String redirectUri;
        public final String authUrl;
        public final long expiresAtMs;

        public PendingTx(Config config, String state, String codeVerifier,
                         String codeChallenge, String redirectUri, String authUrl, long expiresAtMs) {
            this.config = config;
            this.state = state;
            this.codeVerifier = codeVerifier;
            this.codeChallenge = codeChallenge;
            this.redirectUri = redirectUri;
            this.authUrl = authUrl;
            this.expiresAtMs = expiresAtMs;
        }
    }

    public static final class ExchangeResult {
        public final boolean ok;
        public final String message;
        @Nullable public final ProviderConnection connection;

        public ExchangeResult(boolean ok, String message, @Nullable ProviderConnection connection) {
            this.ok = ok;
            this.message = message;
            this.connection = connection;
        }
    }

    private CustomOAuthPkceClient() {}

    public static String secretVaultKey(String providerId) {
        return KEY_SECRET_PREFIX + ProviderTemplateRegistry.safeId(providerId);
    }

    /** Saves non-secret OAuth config in SharedPreferences and seals optional client_secret strictly in Keystore. */
    public static void saveConfig(@NonNull Context ctx, @NonNull Config cfg, @Nullable String clientSecret) {
        Context app = ctx.getApplicationContext();
        try {
            JSONObject obj = new JSONObject()
                    .put("provider_id", cfg.providerId)
                    .put("name", cfg.name)
                    .put("client_id", cfg.clientId)
                    .put("authorize_url", cfg.authorizeUrl)
                    .put("token_url", cfg.tokenUrl)
                    .put("scopes", cfg.scopes)
                    .put("api_base_url", cfg.apiBaseUrl)
                    .put("verify_url", cfg.verifyUrl);
            app.getSharedPreferences(PREF_META, Context.MODE_PRIVATE)
                    .edit().putString("cfg_" + cfg.providerId, obj.toString()).apply();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to save OAuth config: " + e.getMessage(), e);
        }
        if (clientSecret != null && !clientSecret.trim().isEmpty()) {
            CredentialVault vault = new CredentialVault(app);
            if (!vault.isAvailable()) {
                throw new SecurityException("Android Keystore unavailable; refusing to persist client_secret.");
            }
            vault.store(secretVaultKey(cfg.providerId), clientSecret.trim());
        }
    }

    @Nullable
    public static Config loadConfig(@NonNull Context ctx, @NonNull String providerId) {
        String id = ProviderTemplateRegistry.safeId(providerId);
        try {
            String raw = ctx.getApplicationContext()
                    .getSharedPreferences(PREF_META, Context.MODE_PRIVATE)
                    .getString("cfg_" + id, null);
            if (raw == null || raw.isEmpty()) return null;
            JSONObject o = new JSONObject(raw);
            return new Config(
                    o.optString("provider_id", id),
                    o.optString("name", id),
                    o.optString("client_id", ""),
                    o.optString("authorize_url", ""),
                    o.optString("token_url", ""),
                    o.optString("scopes", ""),
                    o.optString("api_base_url", ""),
                    o.optString("verify_url", "")
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static PendingTx begin(@NonNull Context ctx, @NonNull Config cfg, @NonNull String redirectUri) throws Exception {
        String authBase = cfg.authorizeUrl.trim();
        if (!authBase.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalArgumentException("Authorize URL must use HTTPS.");
        }
        if (!cfg.tokenUrl.trim().toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalArgumentException("Token URL must use HTTPS.");
        }
        if (cfg.clientId.trim().isEmpty()) {
            throw new IllegalArgumentException("Client ID is required for OAuth PKCE.");
        }

        byte[] vBytes = new byte[32];
        new SecureRandom().nextBytes(vBytes);
        String verifier = Base64.encodeToString(vBytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        byte[] cBytes = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        String challenge = Base64.encodeToString(cBytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);

        byte[] sBytes = new byte[24];
        new SecureRandom().nextBytes(sBytes);
        StringBuilder stateSb = new StringBuilder();
        for (byte b : sBytes) stateSb.append(String.format(Locale.US, "%02x", b));
        String state = stateSb.toString();

        String authUrl = buildAuthorizeUrl(authBase, cfg.clientId, redirectUri, cfg.scopes, state, challenge);
        long expires = System.currentTimeMillis() + 600_000L;

        // Persist minimal recovery state (verifier sealed in Keystore) so Paste Redirect URL works after timeout.
        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore unavailable; failing closed.");
        }
        vault.store(KEY_TX_VERIFIER, verifier);
        app.getSharedPreferences(PREF_META, Context.MODE_PRIVATE).edit()
                .putString(KEY_TX_ID, cfg.providerId)
                .putString(KEY_TX_STATE, state)
                .putString(KEY_TX_REDIRECT, redirectUri)
                .putLong(KEY_TX_EXPIRES, expires)
                .apply();

        return new PendingTx(cfg, state, verifier, challenge, redirectUri, authUrl, expires);
    }

    public static String buildAuthorizeUrl(String authorizeBase,
                                           String clientId,
                                           String redirectUri,
                                           @Nullable String scopes,
                                           String state,
                                           String codeChallenge) throws Exception {
        String sep = authorizeBase.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(authorizeBase).append(sep)
                .append("response_type=code")
                .append("&client_id=").append(enc(clientId))
                .append("&redirect_uri=").append(enc(redirectUri))
                .append("&state=").append(enc(state))
                .append("&code_challenge=").append(enc(codeChallenge))
                .append("&code_challenge_method=S256");
        if (scopes != null && !scopes.trim().isEmpty()) {
            sb.append("&scope=").append(enc(scopes.trim()));
        }
        return sb.toString();
    }

    /** Parses ?code=...&state=... (or error=...) from a pasted or loopback-captured redirect URL. */
    public static Map<String, String> parseCallbackUrl(@Nullable String rawUrl) throws Exception {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Paste the full redirect URL containing ?code=...&state=...");
        }
        String trimmed = rawUrl.trim().replaceAll("[\\r\\n]+", "");
        URI uri = new URI(trimmed);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean validScheme = ("http".equals(scheme) && ("127.0.0.1".equals(host) || "localhost".equals(host)))
                || "ocean".equals(scheme)
                || "studio.ocean.app".equals(scheme);
        if (!validScheme) {
            throw new IllegalArgumentException("Redirect URL must be a loopback (127.0.0.1/localhost) or ocean:// callback URL.");
        }
        String rawQuery = uri.getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            throw new IllegalArgumentException("Redirect URL has no query parameters (?code=...&state=...).");
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            String[] kv = pair.split("=", 2);
            String k = URLDecoder.decode(kv[0], "UTF-8");
            String v = kv.length > 1 ? URLDecoder.decode(kv[1], "UTF-8") : "";
            if (params.put(k, v) != null) {
                throw new IllegalArgumentException("Duplicate callback parameter: " + k);
            }
        }
        return params;
    }

    public static ExchangeResult exchangeFromCallbackUrl(@NonNull Context ctx,
                                                         @Nullable PendingTx tx,
                                                         @NonNull String rawCallbackUrl,
                                                         boolean mirrorAuthJson) {
        try {
            Context app = ctx.getApplicationContext();
            SharedPreferences prefs = app.getSharedPreferences(PREF_META, Context.MODE_PRIVATE);
            CredentialVault vault = new CredentialVault(app);

            Config cfg;
            String expectedState;
            String verifier;
            String redirectUri;
            long expiresAt;

            if (tx != null) {
                cfg = tx.config;
                expectedState = tx.state;
                verifier = tx.codeVerifier;
                redirectUri = tx.redirectUri;
                expiresAt = tx.expiresAtMs;
            } else {
                String id = prefs.getString(KEY_TX_ID, "");
                cfg = id.isEmpty() ? null : loadConfig(app, id);
                expectedState = prefs.getString(KEY_TX_STATE, "");
                verifier = vault.retrieve(KEY_TX_VERIFIER);
                redirectUri = prefs.getString(KEY_TX_REDIRECT, "");
                expiresAt = prefs.getLong(KEY_TX_EXPIRES, 0L);
            }

            if (cfg == null || expectedState.isEmpty() || verifier == null || verifier.isEmpty() || redirectUri.isEmpty()) {
                return new ExchangeResult(false, "No pending OAuth PKCE transaction found. Launch OAuth first.", null);
            }
            if (System.currentTimeMillis() > expiresAt) {
                return new ExchangeResult(false, "OAuth PKCE transaction expired. Launch authorization again.", null);
            }

            Map<String, String> params = parseCallbackUrl(rawCallbackUrl);
            if (params.containsKey("error")) {
                String errDesc = params.get("error_description");
                return new ExchangeResult(false, "Provider denied access: " + params.get("error")
                        + (errDesc != null && !errDesc.isEmpty() ? " (" + errDesc + ")" : ""), null);
            }
            String code = params.get("code");
            String state = params.get("state");
            if (code == null || code.isEmpty()) {
                return new ExchangeResult(false, "Callback URL is missing the 'code' parameter.", null);
            }
            if (state == null || !MessageDigest.isEqual(
                    expectedState.getBytes(StandardCharsets.UTF_8),
                    state.getBytes(StandardCharsets.UTF_8))) {
                return new ExchangeResult(false, "OAuth state mismatch (possible replay or wrong callback URL).", null);
            }

            String clientSecret = vault.retrieve(secretVaultKey(cfg.providerId));
            StringBuilder form = new StringBuilder()
                    .append("grant_type=authorization_code")
                    .append("&client_id=").append(enc(cfg.clientId))
                    .append("&code=").append(enc(code))
                    .append("&redirect_uri=").append(enc(redirectUri))
                    .append("&code_verifier=").append(enc(verifier));
            if (clientSecret != null && !clientSecret.trim().isEmpty()) {
                form.append("&client_secret=").append(enc(clientSecret.trim()));
            }

            JSONObject tokenResp = postForm(cfg.tokenUrl, form.toString());
            String accessToken = tokenResp.optString("access_token", "").trim();
            String refreshToken = tokenResp.optString("refresh_token", "").trim();
            long expiresInSec = tokenResp.optLong("expires_in", 3600L);
            if (accessToken.isEmpty()) {
                String err = tokenResp.optString("error_description", tokenResp.optString("error", "No access_token returned"));
                return new ExchangeResult(false, "Token exchange failed: " + err, null);
            }

            // Clear one-use PKCE verifier after successful exchange
            vault.delete(KEY_TX_VERIFIER);
            prefs.edit().remove(KEY_TX_STATE).remove(KEY_TX_EXPIRES).apply();

            String verifyTarget = !cfg.verifyUrl.isEmpty()
                    ? cfg.verifyUrl
                    : defaultBearerVerifyUrl(cfg.apiBaseUrl);
            if (!verifyTarget.isEmpty()) {
                SessionCookieFallback.VerifyResult vr = SessionCookieFallback.verifyLive(
                        verifyTarget, accessToken, ProviderTemplateRegistry.VERIFY_BEARER_API, "", "");
                if (!vr.ok) {
                    return new ExchangeResult(false, "Token received but live verification failed: " + vr.message, null);
                }
            }

            String ref = vault.store(accessToken);
            long expiresEpoch = System.currentTimeMillis() + expiresInSec * 1000L;
            CredentialRecord rec = new CredentialRecord(
                    cfg.providerId,
                    "oauth_pkce",
                    accessToken,
                    refreshToken.isEmpty() ? null : refreshToken,
                    null,
                    expiresEpoch,
                    Collections.singletonList("session:bearer"),
                    null,
                    null,
                    cfg.name + " (OAuth PKCE)",
                    "OAuth 2.0 PKCE",
                    System.currentTimeMillis(),
                    System.currentTimeMillis(),
                    1L
            );
            vault.storeRecord(rec);

            ProviderConnection conn = new ProviderConnection(
                    UUID.randomUUID().toString(),
                    cfg.providerId,
                    cfg.name + " (OAuth PKCE)",
                    AuthStrategy.DIRECT_OAUTH,
                    ConnectionStatus.CONNECTED,
                    cfg.apiBaseUrl.isEmpty() ? verifyTarget : cfg.apiBaseUrl,
                    "custom",
                    ref,
                    null,
                    Collections.singletonList("session:bearer"),
                    expiresEpoch,
                    QuotaSnapshot.unknown("OAuth 2.0 PKCE · verified", "oauth-pkce"),
                    null,
                    System.currentTimeMillis()
            );
            new ProviderConnectionStore(app).save(conn);
            OceanAuthJsonStore.setCookieMirrorEnabled(app, mirrorAuthJson);
            new OceanAuthJsonStore(app).sync();
            OceanMcpHostService.notifyToolsChanged();
            return new ExchangeResult(true, cfg.name + " connected via OAuth PKCE", conn);
        } catch (Exception e) {
            return new ExchangeResult(false, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), null);
        }
    }

    public static String defaultBearerVerifyUrl(@Nullable String apiBaseUrl) {
        if (apiBaseUrl == null || apiBaseUrl.trim().isEmpty()) return "";
        String base = apiBaseUrl.trim().replaceAll("/+$", "");
        if (base.endsWith("/models")) return base;
        if (base.endsWith("/v1")) return base + "/models";
        return base + "/v1/models";
    }

    private static JSONObject postForm(String tokenUrl, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(tokenUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(12_000);
        conn.setReadTimeout(15_000);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setRequestProperty("Accept", "application/json");
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null && sb.length() < 65536) {
                        sb.append(line);
                    }
                }
            }
            String text = sb.toString().trim();
            if (text.isEmpty()) {
                return new JSONObject().put("error", "HTTP " + code);
            }
            return new JSONObject(text);
        } finally {
            conn.disconnect();
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }
}
