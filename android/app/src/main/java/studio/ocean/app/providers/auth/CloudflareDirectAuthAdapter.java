package studio.ocean.app.providers.auth;

import android.content.Context;
import android.net.Uri;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.json.JSONObject;
import studio.ocean.app.providers.model.ModelDescriptor;
import studio.ocean.app.providers.model.QuotaSnapshot;
import studio.ocean.app.providers.state.CredentialVault;

/**
 * Official Cloudflare OAuth 2.0 Authorization Code + PKCE (S256) adapter.
 * Connects directly to dash.cloudflare.com/oauth2/auth and verifies tokens live
 * against https://api.cloudflare.com/client/v4/user/tokens/verify.
 * Never embeds stolen client secrets or dummy tokens.
 */
public final class CloudflareDirectAuthAdapter implements DirectAuthAdapter {
    public static final String AUTH_ENDPOINT = "https://dash.cloudflare.com/oauth2/auth";
    public static final String TOKEN_ENDPOINT = "https://dash.cloudflare.com/oauth2/token";
    public static final String VERIFY_ENDPOINT = "https://api.cloudflare.com/client/v4/user/tokens/verify";
    public static final String DEFAULT_SCOPES = "account:read user:read workers_scripts:write";

    private final CredentialVault vault;

    public CloudflareDirectAuthAdapter(Context context) {
        this.vault = new CredentialVault(context.getApplicationContext());
    }

    private String clientId() {
        String id = vault.retrieve("oauth_client_id_cloudflare");
        return (id == null || id.trim().isEmpty()) ? null : id.trim();
    }

    @Override
    public Availability preflight(Context ctx) {
        if (clientId() == null) {
            return Availability.unavailable(
                    "Cloudflare Direct OAuth requires your Cloudflare OAuth Client ID (Manage Account → OAuth clients, PKCE enabled, redirect URI: ocean://auth/callback).\n\n"
                    + "Configure it in Provider Settings or connect directly with a Cloudflare API Token.");
        }
        return Availability.available();
    }

    @Override
    public AuthStartResult start(AuthRequest request) throws Exception {
        String cid = request.clientId != null ? request.clientId : clientId();
        if (cid == null) throw new IllegalStateException("Cloudflare OAuth Client ID not configured.");
        String redirect = request.redirectUri != null ? request.redirectUri : "ocean://auth/callback";
        String url = AUTH_ENDPOINT
                + "?response_type=code"
                + "&client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&redirect_uri=" + URLEncoder.encode(redirect, "UTF-8")
                + "&scope=" + URLEncoder.encode(DEFAULT_SCOPES, "UTF-8")
                + "&state=" + URLEncoder.encode(request.state, "UTF-8")
                + "&code_challenge=" + URLEncoder.encode(request.codeChallenge, "UTF-8")
                + "&code_challenge_method=S256";
        return AuthStartResult.browser(url);
    }

    @Override
    public AuthResult handleCallback(Uri callback, AuthRequest originalRequest) throws Exception {
        String code = callback.getQueryParameter("code");
        if (code == null || code.trim().isEmpty()) {
            return AuthResult.failure("Cloudflare OAuth callback missing code parameter.");
        }
        String cid = originalRequest.clientId != null ? originalRequest.clientId : clientId();
        if (cid == null) return AuthResult.failure("Cloudflare OAuth Client ID missing during token exchange.");
        String body = "grant_type=authorization_code"
                + "&code=" + URLEncoder.encode(code, "UTF-8")
                + "&client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&code_verifier=" + URLEncoder.encode(originalRequest.codeVerifier, "UTF-8")
                + "&redirect_uri=" + URLEncoder.encode(originalRequest.redirectUri, "UTF-8");
        JSONObject res = postForm(TOKEN_ENDPOINT, body);
        if (res.has("error")) {
            return AuthResult.failure("Cloudflare token exchange failed: " + res.optString("error_description", res.optString("error")));
        }
        String access = res.optString("access_token", "");
        if (access.isEmpty()) return AuthResult.failure("Cloudflare returned empty access_token.");
        String refresh = res.optString("refresh_token", null);
        long expMs = System.currentTimeMillis() + (res.optLong("expires_in", 3600L) * 1000L);
        return AuthResult.success(access, refresh, expMs, "cloudflare_account", "Cloudflare Account", "OAuth 2.0 PKCE");
    }

    @Override
    public AuthResult pollDeviceCode(String transactionId) {
        return AuthResult.failure("Cloudflare uses Authorization Code + PKCE (not device code).");
    }

    @Override
    public AuthResult refresh(String refreshToken) throws Exception {
        String cid = clientId();
        if (cid == null || refreshToken == null || refreshToken.isEmpty()) {
            return AuthResult.failure("Missing client ID or refresh token.");
        }
        String body = "grant_type=refresh_token"
                + "&refresh_token=" + URLEncoder.encode(refreshToken, "UTF-8")
                + "&client_id=" + URLEncoder.encode(cid, "UTF-8");
        JSONObject res = postForm(TOKEN_ENDPOINT, body);
        if (res.has("error")) return AuthResult.failure(res.optString("error_description", res.optString("error")));
        long expMs = System.currentTimeMillis() + (res.optLong("expires_in", 3600L) * 1000L);
        return AuthResult.success(res.getString("access_token"), res.optString("refresh_token", refreshToken), expMs,
                "cloudflare_account", "Cloudflare Account", "OAuth 2.0 PKCE");
    }

    @Override
    public List<ModelDescriptor> discoverModels(String accessToken) {
        return Collections.emptyList();
    }

    @Override
    public QuotaSnapshot fetchQuota(String accessToken) {
        return QuotaSnapshot.unknown("Cloudflare Workers / Relay account", "cloudflare-oauth");
    }

    @Override
    public boolean probe(String accessToken, String model) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(VERIFY_ENDPOINT).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Authorization", "Bearer " + accessToken);
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        String body = readStream(in);
        conn.disconnect();
        if (code < 200 || code >= 300) return false;
        JSONObject obj = new JSONObject(body);
        return obj.optBoolean("success", false);
    }

    @Override
    public void logout(String accessToken) {}

    private static JSONObject postForm(String urlStr, String formBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(12000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setRequestProperty("Accept", "application/json");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(formBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String raw = readStream(code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream());
        conn.disconnect();
        return raw.isEmpty() ? new JSONObject().put("error", "http_" + code) : new JSONObject(raw);
    }

    private static String readStream(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
