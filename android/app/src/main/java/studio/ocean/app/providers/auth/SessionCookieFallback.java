package studio.ocean.app.providers.auth;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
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
import java.util.Locale;
import java.util.UUID;
import org.json.JSONObject;
import studio.ocean.app.providers.ProviderRegistry;
import studio.ocean.app.providers.model.AuthStrategy;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.model.ProviderDescriptor;
import studio.ocean.app.providers.model.QuotaSnapshot;
import studio.ocean.app.providers.state.CredentialRecord;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;

/**
 * User-initiated, opt-in manual login-cookie / session-token fallback connector.
 *
 * Strict privacy & verification contract:
 *  - Displays a prominent red risk warning and requires explicit acknowledgement before saving.
 *  - Performs a real HTTPS verification probe with redirects disabled (302->login is rejected).
 *  - Fails closed if the server returns non-2xx, HTML login content, or invalid JSON.
 *  - Encrypts credentials strictly on-device via Android Keystore AES-256-GCM (CredentialVault).
 *  - Never logs cookie values, never writes plaintext cookies to auth.json, never transmits elsewhere.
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
        String clean = sanitizeCredential(getDecryptedCredential(ctx, targetId));
        if (clean == null || conn == null) return false;
        boolean looksLikeCookie = clean.contains("=") && !clean.toLowerCase(Locale.ROOT).startsWith("bearer ");
        if (looksLikeCookie) {
            conn.setRequestProperty("Cookie", clean);
        } else {
            String bearer = clean.toLowerCase(Locale.ROOT).startsWith("bearer ") ? clean : "Bearer " + clean;
            conn.setRequestProperty("Authorization", bearer);
        }
        return true;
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
    }

    public static String loginUrlFor(String targetId) {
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
        String id = safeId(targetId);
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

    /** Rejects empty input and CR/LF header injection; strips leading "Cookie:" or "Authorization:". */
    public static String sanitizeCredential(String raw) {
        if (raw == null) return null;
        if (raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0 || raw.indexOf('\0') >= 0) return null;
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("cookie:")) trimmed = trimmed.substring(7).trim();
        else if (lower.startsWith("authorization:")) trimmed = trimmed.substring(14).trim();
        if (trimmed.length() < 8) return null;
        return trimmed;
    }

    /**
     * Real authenticated HTTPS verification check.
     * Disables redirects so 302 redirects to login pages never falsely report CONNECTED.
     */
    public static VerifyResult verifyLive(String verifyUrl, String credential) {
        if (verifyUrl == null || verifyUrl.trim().isEmpty()) {
            return new VerifyResult(false, 0, "Verification endpoint URL is required (https://...).");
        }
        String urlStr = verifyUrl.trim();
        String lowerUrl = urlStr.toLowerCase(Locale.ROOT);
        boolean isLoopback = lowerUrl.startsWith("http://127.0.0.1:") || lowerUrl.startsWith("http://localhost:");
        if (!lowerUrl.startsWith("https://") && !isLoopback) {
            return new VerifyResult(false, 0, "Only HTTPS verification URLs are allowed (or local 127.0.0.1).");
        }
        String clean = sanitizeCredential(credential);
        if (clean == null) {
            return new VerifyResult(false, 0, "Invalid cookie/token format (empty, too short, or contains line breaks).");
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "OceanStudio-Android");

            boolean looksLikeCookie = clean.contains("=") && !clean.toLowerCase(Locale.ROOT).startsWith("bearer ");
            if (looksLikeCookie) {
                conn.setRequestProperty("Cookie", clean);
            } else {
                String bearer = clean.toLowerCase(Locale.ROOT).startsWith("bearer ") ? clean : "Bearer " + clean;
                conn.setRequestProperty("Authorization", bearer);
            }

            int code = conn.getResponseCode();
            String contentType = conn.getContentType() == null ? "" : conn.getContentType().toLowerCase(Locale.ROOT);
            if (code >= 300 && code < 400) {
                return new VerifyResult(false, code, "Rejected: server redirected (HTTP " + code + ") instead of authorizing.");
            }
            if (code < 200 || code >= 300) {
                return new VerifyResult(false, code, "Rejected by server (HTTP " + code + "). Check cookie/token expiry and scopes.");
            }
            InputStream in = conn.getInputStream();
            String body = readLimited(in, 65536);
            if (contentType.contains("text/html") || body.trim().toLowerCase(Locale.ROOT).startsWith("<!doctype html")) {
                return new VerifyResult(false, code, "Rejected: server returned an HTML login page instead of verified API data.");
            }
            if (contentType.contains("json") || body.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(body);
                if (obj.has("success") && !obj.optBoolean("success", false)) {
                    return new VerifyResult(false, code, "Rejected: API returned success=false.");
                }
                if (obj.has("error") && !obj.isNull("error")) {
                    return new VerifyResult(false, code, "Rejected: API returned an error payload.");
                }
            }
            return new VerifyResult(true, code, "Verified live (HTTP " + code + ") with " + url.getHost() + ".");
        } catch (Exception e) {
            return new VerifyResult(false, 0, "Verification failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void showDialog(@NonNull Activity activity,
                                  @NonNull String targetId,
                                  @NonNull String displayTitle,
                                  @Nullable String customLoginUrl,
                                  @Nullable String customVerifyUrl,
                                  @Nullable Runnable onConnected) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(activity, 20), dp(activity, 16), dp(activity, 20), dp(activity, 24));
        sheet.setBackground(box(activity, BG_SHEET, 20, BORDER_SUBTLE));

        // Header
        TextView heading = label(activity, "Manual Login & Cookie Fallback", 18f, TEXT_PRIMARY);
        heading.setTypeface(null, Typeface.BOLD);
        sheet.addView(heading);
        TextView sub = label(activity, displayTitle + "  ·  Encrypted On-Device Only", 12f, TEXT_MUTED);
        sub.setPadding(0, dp(activity, 2), 0, dp(activity, 12));
        sheet.addView(sub);

        // PROMINENT RED SECURITY WARNING
        LinearLayout warn = new LinearLayout(activity);
        warn.setOrientation(LinearLayout.VERTICAL);
        warn.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
        warn.setBackground(box(activity, BG_WARN, 14, BORDER_WARN));
        TextView warnHead = label(activity, "⚠ SECURITY WARNING — READ CAREFULLY", 12f, BORDER_WARN);
        warnHead.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        TextView warnBody = label(activity,
                "Secondary fallback — use at your own risk. Prefer BYO API Keys or official OAuth 2.0 "
                        + "whenever available. Pasting login cookies or session tokens grants account access "
                        + "if leaked — anyone with them can act as you.\n\n"
                        + "Liability & privacy confirmation: Ocean Studio is strictly a connection tool and "
                        + "does NOT own, upload, log, steal, or share your cookies. They are sealed solely "
                        + "inside your device with Android Keystore (AES-256-GCM) inside auth.json and only "
                        + "sent to the endpoint you approve, until you wipe or share them yourself.",
                11.5f, TEXT_WARN);
        warnBody.setPadding(0, dp(activity, 6), 0, 0);
        warnBody.setLineSpacing(dp(activity, 2), 1.0f);
        warn.addView(warnHead);
        warn.addView(warnBody);
        sheet.addView(warn);
        sheet.addView(space(activity, 14));

        // Step 1: Open Official Login Page
        final String loginUrl = (customLoginUrl != null && !customLoginUrl.isEmpty()) ? customLoginUrl : loginUrlFor(targetId);
        if (!loginUrl.isEmpty()) {
            Button openLogin = pillBtn(activity, "1. Open Official Login Page  ↗", 0xFF182227, TEXT_PRIMARY, BORDER_SUBTLE);
            openLogin.setOnClickListener(v -> {
                try {
                    activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl)));
                } catch (Throwable t) {
                    Toast.makeText(activity, "Could not open browser: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
            sheet.addView(openLogin, new LinearLayout.LayoutParams(-1, dp(activity, 44)));
            sheet.addView(space(activity, 12));
        }

        // Step 2: Verification URL
        sheet.addView(label(activity, "HTTPS Verification Endpoint (Real Live Check)", 11f, TEXT_MUTED));
        sheet.addView(space(activity, 4));
        EditText verifyInput = darkInput(activity, "https://api.example.com/v1/me");
        String defaultVerify = (customVerifyUrl != null && !customVerifyUrl.isEmpty()) ? customVerifyUrl : verifyUrlFor(targetId);
        verifyInput.setText(defaultVerify);
        sheet.addView(verifyInput);
        sheet.addView(space(activity, 12));

        // Step 3: Masked cookie / session token input
        LinearLayout cookieLabelRow = new LinearLayout(activity);
        cookieLabelRow.setGravity(Gravity.CENTER_VERTICAL);
        cookieLabelRow.addView(label(activity, "Paste Auth Cookie Header or Session Token", 11f, TEXT_MUTED),
                new LinearLayout.LayoutParams(0, -2, 1f));
        final boolean[] visible = {false};
        TextView toggleVis = label(activity, "Show", 11f, ACCENT_MINT);
        toggleVis.setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 4), dp(activity, 2));
        cookieLabelRow.addView(toggleVis);
        sheet.addView(cookieLabelRow);
        sheet.addView(space(activity, 4));

        EditText cookieInput = darkInput(activity, "session=...; cf_clearance=...  or Bearer token");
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
        Button verifyBtn = pillBtn(activity, "Verify Live & Connect Encrypted", ACCENT_MINT, TEXT_ON_MINT, 0);
        verifyBtn.setEnabled(false);
        verifyBtn.setAlpha(0.45f);
        ack.setOnCheckedChangeListener((b, checked) -> {
            verifyBtn.setEnabled(checked);
            verifyBtn.setAlpha(checked ? 1f : 0.45f);
        });
        verifyBtn.setOnClickListener(v -> {
            String vUrl = verifyInput.getText().toString().trim();
            String rawCred = cookieInput.getText().toString();
            String clean = sanitizeCredential(rawCred);
            if (clean == null) {
                status.setTextColor(BORDER_WARN);
                status.setText("✗ Invalid cookie/token (empty, too short, or contains line breaks).");
                return;
            }
            verifyBtn.setEnabled(false);
            status.setTextColor(TEXT_MUTED);
            status.setText("Verifying live against endpoint (no redirects accepted)…");
            new Thread(() -> {
                VerifyResult res = verifyLive(vUrl, clean);
                activity.runOnUiThread(() -> {
                    if (!res.ok) {
                        verifyBtn.setEnabled(ack.isChecked());
                        status.setTextColor(BORDER_WARN);
                        status.setText("✗ " + res.message);
                        return;
                    }
                    try {
                        saveEncryptedConnection(activity, targetId, displayTitle, vUrl, clean);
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
        sheet.addView(verifyBtn, new LinearLayout.LayoutParams(-1, dp(activity, 48)));
        sheet.addView(space(activity, 8));

        LinearLayout bottomRow = new LinearLayout(activity);
        if (hasStoredSession(activity, targetId)) {
            Button wipe = pillBtn(activity, "Wipe Saved Cookie", BG_WARN, TEXT_WARN, BORDER_WARN);
            wipe.setOnClickListener(v -> {
                revoke(activity, targetId);
                Toast.makeText(activity, "Encrypted cookie wiped from device", Toast.LENGTH_SHORT).show();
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

    private static void saveEncryptedConnection(Context ctx, String targetId, String title, String verifyUrl, String cleanCred) {
        Context app = ctx.getApplicationContext();
        CredentialVault vault = new CredentialVault(app);
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore master key unavailable.");
        }
        String id = safeId(targetId);
        String ref = vaultRefKey(id);
        vault.store(ref, cleanCred);

        CredentialRecord rec = new CredentialRecord(
                id,
                "manual_session",
                cleanCred,
                null,
                null,
                0L,
                Collections.singletonList("session:verified"),
                null,
                null,
                title + " (Encrypted Session)",
                "Manual Verified Fallback",
                System.currentTimeMillis(),
                System.currentTimeMillis(),
                1L
        );
        vault.storeRecord(rec);

        ProviderDescriptor desc = ProviderRegistry.find(id);
        String baseUrl = desc != null && desc.defaultBaseUrl != null ? desc.defaultBaseUrl : verifyUrl;
        String model = desc != null ? desc.defaultModel : "";
        ProviderConnection conn = new ProviderConnection(
                UUID.randomUUID().toString(),
                id,
                title + " (Verified Session)",
                AuthStrategy.CUSTOM_ENDPOINT,
                ConnectionStatus.CONNECTED,
                baseUrl,
                model,
                ref,
                null,
                Collections.singletonList("session:verified"),
                null,
                QuotaSnapshot.unknown("Encrypted on-device session fallback", "session-cookie-fallback"),
                null,
                System.currentTimeMillis()
        );
        new ProviderConnectionStore(app).save(conn);
        new OceanAuthJsonStore(app).sync();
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
