package studio.ocean.app.providers.auth;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.providers.state.CredentialVault;

/**
 * Roblox Cross-Device Quick Sign-In adapter (inspired directly by Rustudio-Android).
 *
 * Flow:
 *  1. POST https://apis.roblox.com/auth-token-service/v1/login/create  -> { code, privateKey }
 *  2. User enters the short code at https://www.roblox.com/crossdevicelogin/ConfirmCode
 *  3. Poll POST https://apis.roblox.com/auth-token-service/v1/login/status
 *     (reusing x-csrf-token + non-session WAF/guest Set-Cookie values across calls)
 *  4. On "Validated", POST https://auth.roblox.com/v2/login with
 *     { ctype: "AuthToken", cvalue: code, password: privateKey }
 *     -> captures a dedicated Set-Cookie: .ROBLOSECURITY=... without ever reading browser cookies.
 *  5. Verifies identity via GET https://users.roblox.com/v1/users/authenticated.
 *
 * Security:
 *  - Pending privateKey and final .ROBLOSECURITY are sealed strictly in Android Keystore AES-256-GCM.
 *  - Never logs privateKey, CSRF tokens, or .ROBLOSECURITY.
 *  - Respects rblx-challenge-id (fails fast with actionable message instead of looping).
 */
public final class RobloxQuickLoginAdapter {
    public static final String CONFIRM_URL = "https://www.roblox.com/crossdevicelogin/ConfirmCode";
    public static final String CREATE_URL = "https://apis.roblox.com/auth-token-service/v1/login/create";
    public static final String STATUS_URL = "https://apis.roblox.com/auth-token-service/v1/login/status";
    public static final String LOGIN_URL = "https://auth.roblox.com/v2/login";
    public static final String AUTHENTICATED_URL = "https://users.roblox.com/v1/users/authenticated";
    private static final String ROBLOX_ORIGIN = "https://www.roblox.com";
    private static final String ROBLOX_REFERER = "https://www.roblox.com/";
    private static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";
    private static final String SESSION_COOKIE = ".ROBLOSECURITY";
    private static final String VAULT_PENDING_KEY = "roblox_quick_login_pending";
    private static final long PENDING_TTL_MS = 10L * 60L * 1000L;
    private static final int CSRF_MAX_RETRIES = 3;

    public enum StatusKind { CREATED, USER_LINKED, VALIDATED, CANCELLED, EXPIRED }

    public static final class StatusResult {
        public final StatusKind kind;
        @Nullable public final String accountName;
        public StatusResult(StatusKind kind, @Nullable String accountName) {
            this.kind = kind;
            this.accountName = accountName;
        }
    }

    public static final class PendingSession {
        public final String code;
        private final String privateKey;
        public final long startedAtMs;
        private String csrfToken;
        private final Map<String, String> handshakeCookies = new LinkedHashMap<>();

        public PendingSession(String code, String privateKey, long startedAtMs) {
            this.code = code;
            this.privateKey = privateKey;
            this.startedAtMs = startedAtMs;
        }

        public StatusResult pollStatus() throws Exception {
            return pollStatusAt(STATUS_URL);
        }

        public StatusResult pollStatusAt(String url) throws Exception {
            JSONObject body = new JSONObject().put("code", code).put("privateKey", privateKey);
            HttpResult r = postWithCsrf(url, body, this);
            if (r.code == 400 || r.code == 404) return new StatusResult(StatusKind.EXPIRED, null);
            if (r.code != 200) throw new IllegalStateException(actionableError("status check", r));
            JSONObject json = new JSONObject(r.body);
            String st = json.optString("status", "");
            if ("UserLinked".equals(st)) {
                String acct = json.optString("accountName", "");
                return new StatusResult(StatusKind.USER_LINKED, acct.isEmpty() ? null : acct);
            }
            if ("Validated".equals(st)) return new StatusResult(StatusKind.VALIDATED, null);
            if ("Cancelled".equals(st)) return new StatusResult(StatusKind.CANCELLED, null);
            if ("Created".equals(st)) return new StatusResult(StatusKind.CREATED, null);
            return new StatusResult(StatusKind.EXPIRED, null);
        }

        public String exchangeForCookie() throws Exception {
            return exchangeForCookieAt(LOGIN_URL);
        }

        public String exchangeForCookieAt(String url) throws Exception {
            JSONObject body = new JSONObject()
                    .put("ctype", "AuthToken")
                    .put("cvalue", code)
                    .put("password", privateKey);
            HttpResult r = postWithCsrf(url, body, this);
            if (r.sessionCookie != null && !r.sessionCookie.isEmpty()) {
                return SESSION_COOKIE + "=" + r.sessionCookie;
            }
            throw new IllegalStateException(actionableError("sign-in exchange", r));
        }

        private String cookieHeader() {
            if (handshakeCookies.isEmpty()) return null;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : handshakeCookies.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }
    }

    private static final class HttpResult {
        final int code;
        final String body;
        final boolean challenged;
        @Nullable final String sessionCookie;
        HttpResult(int code, String body, boolean challenged, @Nullable String sessionCookie) {
            this.code = code;
            this.body = body;
            this.challenged = challenged;
            this.sessionCookie = sessionCookie;
        }
    }

    private RobloxQuickLoginAdapter() {}

    public static PendingSession start() throws Exception {
        return startAt(CREATE_URL);
    }

    public static PendingSession startAt(String url) throws Exception {
        PendingSession holder = new PendingSession("", "", System.currentTimeMillis());
        HttpResult r = postWithCsrf(url, new JSONObject(), holder);
        if (r.code != 200) throw new IllegalStateException(actionableError("code creation", r));
        JSONObject json = new JSONObject(r.body);
        String code = json.optString("code", "").trim();
        String priv = json.optString("privateKey", "").trim();
        if (code.isEmpty() || priv.isEmpty()) {
            throw new IllegalStateException("Roblox sign-in reply did not include a code.");
        }
        PendingSession session = new PendingSession(code, priv, System.currentTimeMillis());
        session.csrfToken = holder.csrfToken;
        session.handshakeCookies.putAll(holder.handshakeCookies);
        return session;
    }

    public static void savePending(@NonNull Context ctx, @NonNull PendingSession session) {
        try {
            CredentialVault vault = new CredentialVault(ctx.getApplicationContext());
            if (!vault.isAvailable()) return;
            JSONObject o = new JSONObject()
                    .put("code", session.code)
                    .put("privateKey", session.privateKey)
                    .put("startedAtMs", session.startedAtMs);
            vault.store(VAULT_PENDING_KEY, o.toString());
        } catch (Throwable ignored) {}
    }

    @Nullable
    public static PendingSession loadPending(@NonNull Context ctx) {
        try {
            CredentialVault vault = new CredentialVault(ctx.getApplicationContext());
            String raw = vault.retrieve(VAULT_PENDING_KEY);
            if (raw == null || raw.isEmpty()) return null;
            JSONObject o = new JSONObject(raw);
            long started = o.optLong("startedAtMs", 0L);
            if (System.currentTimeMillis() - started > PENDING_TTL_MS) {
                clearPending(ctx);
                return null;
            }
            String code = o.optString("code", "");
            String priv = o.optString("privateKey", "");
            if (code.isEmpty() || priv.isEmpty()) {
                clearPending(ctx);
                return null;
            }
            return new PendingSession(code, priv, started);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void clearPending(@NonNull Context ctx) {
        try {
            new CredentialVault(ctx.getApplicationContext()).delete(VAULT_PENDING_KEY);
        } catch (Throwable ignored) {}
    }

    private static HttpResult postWithCsrf(String urlStr, JSONObject payload, PendingSession session) throws Exception {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        boolean isLoopback = urlStr.startsWith("http://127.0.0.1:") || urlStr.startsWith("http://localhost:");
        for (int attempt = 0; attempt <= CSRF_MAX_RETRIES; attempt++) {
            HttpURLConnection conn = (HttpURLConnection) (isLoopback
                    ? new URL(urlStr).openConnection(Proxy.NO_PROXY)
                    : new URL(urlStr).openConnection());
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setFixedLengthStreamingMode(bytes.length);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Origin", ROBLOX_ORIGIN);
            conn.setRequestProperty("Referer", ROBLOX_REFERER);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            if (session.csrfToken != null && !session.csrfToken.isEmpty()) {
                conn.setRequestProperty("x-csrf-token", session.csrfToken);
            }
            String ck = session.cookieHeader();
            if (ck != null) conn.setRequestProperty("Cookie", ck);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            int code = conn.getResponseCode();
            String freshCsrf = conn.getHeaderField("x-csrf-token");
            boolean challenged = conn.getHeaderField("rblx-challenge-id") != null;
            String capturedSession = extractSetCookies(conn, session.handshakeCookies);
            InputStream in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            String body = readLimited(in, 65536);
            conn.disconnect();

            if (capturedSession != null && !capturedSession.isEmpty()) {
                return new HttpResult(code, body, challenged, capturedSession);
            }
            if (code == 403 && !challenged && freshCsrf != null && !freshCsrf.trim().isEmpty()) {
                String cleanCsrf = freshCsrf.trim();
                if (!cleanCsrf.equals(session.csrfToken)) {
                    session.csrfToken = cleanCsrf;
                    continue;
                }
            }
            if (freshCsrf != null && !freshCsrf.trim().isEmpty()) {
                session.csrfToken = freshCsrf.trim();
            }
            return new HttpResult(code, body, challenged, null);
        }
        throw new IllegalStateException("Roblox kept refusing the CSRF token during browser sign-in.");
    }

    @Nullable
    private static String extractSetCookies(HttpURLConnection conn, Map<String, String> nonSessionJar) {
        String sessionVal = null;
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        if (hdrs == null) return null;
        for (Map.Entry<String, List<String>> entry : hdrs.entrySet()) {
            if (entry.getKey() == null || !"set-cookie".equalsIgnoreCase(entry.getKey())) continue;
            for (String raw : entry.getValue()) {
                if (raw == null) continue;
                String pair = raw.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String name = pair.substring(0, eq).trim();
                String val = pair.substring(eq + 1).trim();
                if (SESSION_COOKIE.equalsIgnoreCase(name)) {
                    if (!val.isEmpty()) sessionVal = val;
                } else if (!name.isEmpty()) {
                    if (val.isEmpty()) nonSessionJar.remove(name);
                    else nonSessionJar.put(name, val);
                }
            }
        }
        return sessionVal;
    }

    private static String actionableError(String stage, HttpResult r) {
        String detail = "";
        try {
            JSONArray errs = new JSONObject(r.body).optJSONArray("errors");
            if (errs != null && errs.length() > 0) {
                String msg = errs.getJSONObject(0).optString("message", "");
                if (!msg.isEmpty()) detail = ": " + msg;
            }
        } catch (Throwable ignored) {}
        if (r.challenged) {
            return "Roblox requested extra verification during " + stage + " (HTTP " + r.code + detail + "); use Built-In WebView or .ROBLOSECURITY cookie fallback.";
        }
        return "Roblox " + stage + " failed (HTTP " + r.code + detail + ").";
    }

    private static String readLimited(@Nullable InputStream in, int maxBytes) throws Exception {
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
}
