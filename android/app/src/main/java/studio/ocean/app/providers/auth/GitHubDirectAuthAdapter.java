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
 * Official GitHub OAuth Device Authorization Flow (RFC 8628) adapter.
 * Connects to github.com/login/device/code and verifies tokens live against api.github.com/user.
 */
public final class GitHubDirectAuthAdapter implements DirectAuthAdapter {
    private static final String DEVICE_CODE_URL = "https://github.com/login/device/code";
    private static final String TOKEN_URL = "https://github.com/login/oauth/access_token";
    private static final String USER_URL = "https://api.github.com/user";
    private static final String DEFAULT_SCOPES = "repo read:user";

    private final CredentialVault vault;

    public GitHubDirectAuthAdapter(Context context) {
        this.vault = new CredentialVault(context.getApplicationContext());
    }

    private String clientId() {
        String id = vault.retrieve("oauth_client_id_github");
        return (id == null || id.trim().isEmpty()) ? null : id.trim();
    }

    @Override
    public Availability preflight(Context ctx) {
        if (clientId() == null) {
            return Availability.unavailable(
                    "GitHub Device Flow requires your GitHub OAuth App Client ID (with Device Flow enabled).\n\n"
                    + "Configure oauth_client_id_github in Provider Settings or connect with a Personal Access Token.");
        }
        return Availability.available();
    }

    @Override
    public AuthStartResult start(AuthRequest request) throws Exception {
        String cid = request.clientId != null ? request.clientId : clientId();
        if (cid == null) throw new IllegalStateException("GitHub OAuth Client ID not configured.");
        String body = "client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&scope=" + URLEncoder.encode(DEFAULT_SCOPES, "UTF-8");
        JSONObject res = postForm(DEVICE_CODE_URL, body);
        if (res.has("error")) {
            throw new IllegalStateException(res.optString("error_description", res.optString("error")));
        }
        vault.store("github_device_code_" + request.transactionId, res.getString("device_code"));
        return AuthStartResult.deviceCode(
                res.getString("user_code"),
                res.getString("verification_uri"),
                res.optInt("interval", 5),
                res.optInt("expires_in", 900)
        );
    }

    @Override
    public AuthResult handleCallback(Uri callback, AuthRequest originalRequest) {
        return AuthResult.failure("GitHub connector uses RFC 8628 Device Authorization Flow.");
    }

    @Override
    public AuthResult pollDeviceCode(String transactionId) throws Exception {
        String cid = clientId();
        String deviceCode = vault.retrieve("github_device_code_" + transactionId);
        if (cid == null || deviceCode == null) {
            return AuthResult.failure("Missing GitHub OAuth Client ID or device code.");
        }
        String body = "client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&device_code=" + URLEncoder.encode(deviceCode, "UTF-8")
                + "&grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:device_code", "UTF-8");
        JSONObject res = postForm(TOKEN_URL, body);
        if (res.has("access_token")) {
            vault.delete("github_device_code_" + transactionId);
            return AuthResult.success(res.getString("access_token"), null, null, "github_user", "GitHub Account", "Device OAuth");
        }
        return AuthResult.failure(res.optString("error_description", res.optString("error", "authorization_pending")));
    }

    @Override
    public AuthResult refresh(String refreshToken) {
        return AuthResult.failure("GitHub OAuth device tokens do not use refresh tokens.");
    }

    @Override
    public List<ModelDescriptor> discoverModels(String accessToken) {
        return Collections.emptyList();
    }

    @Override
    public QuotaSnapshot fetchQuota(String accessToken) {
        return QuotaSnapshot.unknown("GitHub API connected", "github-device-oauth");
    }

    @Override
    public boolean probe(String accessToken, String model) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(USER_URL).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Authorization", "Bearer " + accessToken);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "OceanStudio-Android");
        int code = conn.getResponseCode();
        conn.disconnect();
        return code >= 200 && code < 300;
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
        InputStream in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
        }
        conn.disconnect();
        return sb.length() == 0 ? new JSONObject().put("error", "http_" + code) : new JSONObject(sb.toString());
    }
}
