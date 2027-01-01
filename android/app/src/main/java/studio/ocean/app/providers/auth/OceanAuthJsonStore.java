package studio.ocean.app.providers.auth;

import android.content.Context;
import android.system.Os;
import androidx.annotation.NonNull;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.OceanPaths;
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
 * OmniRouter-style auth.json registry backed strictly by Android Keystore AES-256-GCM CredentialVault.
 *
 * Security contract:
 *  - Plaintext access_token, refresh_token, or API keys are NEVER persisted in auth.json.
 *  - ~/.ocean/auth.json and ~/auth.json (mode 0600) store metadata, vault references,
 *    expiry timestamps, callback redirect endpoints, and active MCP server endpoint descriptors.
 *  - Importing an external auth.json immediately seals every token into CredentialVault and
 *    rewrites only the redacted metadata ledger.
 */
public final class OceanAuthJsonStore {
    public static final int SCHEMA_VERSION = 1;
    private final Context context;
    private final OceanPaths paths;
    private final CredentialVault vault;
    private final ProviderConnectionStore store;

    public OceanAuthJsonStore(@NonNull Context context) {
        this.context = context.getApplicationContext();
        this.paths = new OceanPaths(this.context);
        this.vault = new CredentialVault(this.context);
        this.store = new ProviderConnectionStore(this.context);
    }

    public File primaryFile() {
        File dir = new File(paths.home(), ".ocean");
        if (!dir.isDirectory()) dir.mkdirs();
        return new File(dir, "auth.json");
    }

    public File homeAliasFile() {
        return new File(paths.home(), "auth.json");
    }

    private static final String PREF_MIRROR = "ocean_auth_json_prefs";
    private static final String KEY_COOKIE_MIRROR = "cookie_mirror_opted_in";

    public static boolean isCookieMirrorEnabled(@NonNull Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREF_MIRROR, Context.MODE_PRIVATE)
                .getBoolean(KEY_COOKIE_MIRROR, false);
    }

    public static void setCookieMirrorEnabled(@NonNull Context ctx, boolean enabled) {
        ctx.getApplicationContext()
                .getSharedPreferences(PREF_MIRROR, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_COOKIE_MIRROR, enabled)
                .apply();
    }

    /** Rebuilds the 0600 metadata-only auth.json ledger from Keystore-backed ProviderConnectionStore. */
    public JSONObject sync() {
        JSONObject root = new JSONObject();
        try {
            boolean mirrorCookies = isCookieMirrorEnabled(context);
            root.put("schema", SCHEMA_VERSION);
            root.put("updatedAt", System.currentTimeMillis());
            root.put("storage", "android-keystore-aes256-gcm");
            root.put("plaintextSecretsStored", false);
            root.put("cookieMirrorOptedIn", mirrorCookies);
            root.put("privacyNotice",
                    "Credentials and optional user-pasted session cookies are encrypted exclusively on this device "
                    + "using your Android Keystore AES-256-GCM key. Ocean Studio does not own, upload, log, or steal "
                    + "your cookies — they are only sent to the provider/plugin endpoint you explicitly authorize.");
            root.put("redirectEndpoints", new JSONArray()
                    .put("ocean://auth/callback")
                    .put("studio.ocean.app://oauth/callback")
                    .put("http://127.0.0.1:8787/callback"));
            String relayUrl = context.getSharedPreferences("ocean_mcp_host", Context.MODE_PRIVATE)
                    .getString("relay_url", "");
            root.put("mcpEndpoint", relayUrl == null ? "" : relayUrl);

            JSONObject providers = new JSONObject();
            List<ProviderConnection> all = store.listAll();
            for (ProviderConnection c : all) {
                boolean isCookieSession = c.credentialRef != null && c.credentialRef.startsWith("fallback_session_");
                JSONObject item = new JSONObject();
                item.put("id", c.id);
                item.put("providerId", c.providerId);
                item.put("displayName", c.displayAccount == null || c.displayAccount.isEmpty() ? c.providerId : c.displayAccount);
                item.put("strategy", c.strategy != null ? c.strategy.name() : "UNKNOWN");
                item.put("authKind", isCookieSession
                        ? "session_cookie_fallback" : (c.strategy != null ? c.strategy.name().toLowerCase(java.util.Locale.ROOT) : "unknown"));
                item.put("status", c.status != null ? c.status.name() : "DISCONNECTED");
                item.put("baseUrl", c.baseUrl == null ? "" : c.baseUrl);
                item.put("defaultModel", c.selectedModel == null ? "" : c.selectedModel);
                item.put("credentialRef", c.credentialRef == null ? "" : c.credentialRef);
                if (!isCookieSession || mirrorCookies) {
                    String sealed = c.credentialRef != null ? vault.getEncryptedEnvelope(c.credentialRef) : null;
                    if (sealed != null) {
                        item.put("encryptedCredential", sealed);
                    }
                }
                item.put("expiresAtEpochMs", c.expiresAtEpochMs != null ? c.expiresAtEpochMs : 0L);
                item.put("verifiedAtEpochMs", c.lastValidatedAtEpochMs);
                JSONArray scopes = new JSONArray();
                if (c.scopes != null) {
                    for (String s : c.scopes) scopes.put(s);
                }
                item.put("scopes", scopes);
                providers.put(c.providerId, item);
            }
            root.put("providers", providers);
            writeSecure(primaryFile(), root.toString(2) + "\n");
            if (mirrorCookies || !all.isEmpty()) {
                writeSecure(homeAliasFile(), root.toString(2) + "\n");
            }
        } catch (Throwable ignored) {}
        return root;
    }

    /**
     * Imports an external auth.json payload (e.g. OmniRouter / CLI / OpenAI / Cloudflare / cookie fallback JSON).
     * Extracts secrets strictly into Android Keystore CredentialVault and never keeps plaintext on disk.
     */
    public int importAuthJson(@NonNull JSONObject incoming) {
        int imported = 0;
        if (!vault.isAvailable()) {
            throw new SecurityException("Android Keystore unavailable; refusing to import credentials.");
        }
        JSONObject providersObj = incoming.optJSONObject("providers");
        if (providersObj == null) {
            providersObj = incoming.optJSONObject("tokens");
        }
        if (providersObj != null) {
            java.util.Iterator<String> keys = providersObj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject entry = providersObj.optJSONObject(key);
                if (entry == null) continue;
                String token = firstNonEmpty(entry, "access_token", "accessToken", "api_key", "apiKey", "token", "cookie", "session_cookie", "cookies");
                String refresh = firstNonEmpty(entry, "refresh_token", "refreshToken");
                if (token == null) continue;
                ProviderDescriptor desc = ProviderRegistry.find(key);
                String providerId = desc != null ? desc.id : key.toLowerCase(java.util.Locale.ROOT).trim();
                String baseUrl = firstNonEmpty(entry, "base_url", "baseUrl");
                if (baseUrl == null && desc != null) baseUrl = desc.defaultBaseUrl;
                if (baseUrl == null) baseUrl = "";
                String model = firstNonEmpty(entry, "default_model", "model");
                if (model == null && desc != null) model = desc.defaultModel;
                String ref = vault.store(token);
                long expiresAt = entry.optLong("expires_at", entry.optLong("expiresAtEpochMs", 0L));
                CredentialRecord rec = new CredentialRecord(
                        providerId,
                        firstNonEmpty(entry, "account_id", "accountId"),
                        token,
                        refresh,
                        null,
                        expiresAt,
                        Collections.emptyList(),
                        null,
                        null,
                        firstNonEmpty(entry, "display_name", "displayName", "label"),
                        "Imported auth.json",
                        System.currentTimeMillis(),
                        System.currentTimeMillis(),
                        1L
                );
                vault.storeRecord(rec);
                AuthStrategy strat = refresh != null ? AuthStrategy.DIRECT_OAUTH : AuthStrategy.API_KEY;
                ProviderConnection conn = new ProviderConnection(
                        UUID.randomUUID().toString(),
                        providerId,
                        desc != null ? desc.title + " (auth.json)" : providerId + " (auth.json)",
                        strat,
                        ConnectionStatus.VERIFYING,
                        baseUrl,
                        model,
                        ref,
                        null,
                        Collections.emptyList(),
                        expiresAt > 0 ? expiresAt : null,
                        QuotaSnapshot.unknown("Imported via auth.json — verify before use", "auth-json-import"),
                        null,
                        0L
                );
                store.save(conn);
                imported++;
            }
        }
        sync();
        return imported;
    }

    private static String firstNonEmpty(JSONObject obj, String... keys) {
        for (String k : keys) {
            String v = obj.optString(k, "").trim();
            if (!v.isEmpty()) return v;
        }
        return null;
    }

    private static void writeSecure(File target, String body) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = File.createTempFile("ocean-auth-", ".tmp", parent);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            try { Os.chmod(tmp.getAbsolutePath(), 0600); } catch (Throwable ignored) {}
            if (!tmp.renameTo(target)) {
                throw new java.io.IOException("Failed atomic auth.json write: " + target);
            }
            try { Os.chmod(target.getAbsolutePath(), 0600); } catch (Throwable ignored) {}
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }
}
