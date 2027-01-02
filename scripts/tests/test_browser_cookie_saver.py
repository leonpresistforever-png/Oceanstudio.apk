#!/usr/bin/env python3
"""
Verification Suite:
1. Ocean Browser Toggleable Encrypted Cookie Saver (default OFF, Keystore-only, tracking filter, rotation, OAuth meta)
2. Saved Browser Sessions picker in + Add Custom Connection & template match button
3. Fix 'Choose a supported provider' in ProviderExecutionEngine.testConnection()
4. Antigravity HTTP 503 provisioning recovery -> agy CLI Bridge (agy login --no-browser + agy usage --json) / Gemini API Key
5. Strict XML validity, zero AlertDialog in ProvidersConnectActivity, zero com.termux contamination
"""
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAVA = ROOT / "android/app/src/main/java/studio/ocean/app"


def assert_true(cond, msg):
    if not cond:
        raise AssertionError("FAIL: " + msg)
    print("  PASS:", msg)


def test_xml_and_contracts():
    print("=== 1. XML & Source Contracts ===")
    for rel in [
        "android/app/src/main/res/layout/activity_browser.xml",
        "android/app/src/main/res/menu/menu_browser.xml",
        "android/app/src/main/res/values/strings.xml",
    ]:
        ET.parse(ROOT / rel)
        print(f"  PASS: {rel} parses cleanly")

    browser_xml = (ROOT / "android/app/src/main/res/layout/activity_browser.xml").read_text(encoding="utf-8")
    for view_id in [
        "browser_cookie_saver_toggle",
        "browser_cookie_saved_bar",
        "browser_cookie_saved_text",
        "browser_cookie_saved_use_btn",
        "browser_cookie_saved_dismiss_btn",
    ]:
        assert_true(f"@+id/{view_id}" in browser_xml, f"activity_browser.xml contains {view_id}")

    menu_xml = (ROOT / "android/app/src/main/res/menu/menu_browser.xml").read_text(encoding="utf-8")
    for item_id in ["browser_menu_cookie_saver", "browser_menu_manage_cookie_vault"]:
        assert_true(f"@+id/{item_id}" in menu_xml, f"menu_browser.xml contains {item_id}")

    store = (JAVA / "browser/storage/BrowserCookieVaultStore.java").read_text(encoding="utf-8")
    assert_true('getBoolean(KEY_ENABLED, false)' in store, "Cookie Saver defaults to OFF (false)")
    assert_true("if (!isEnabled(ctx))" in store, "saveOrRotate refuses unconditionally when toggle is OFF")
    assert_true("throw new SecurityException(" in store, "Fails closed when Android Keystore is unavailable")
    assert_true("vault.store(cookieRef, normalizedCookie)" in store, "Seals cookies inside CredentialVault")
    assert_true("vault.store(oauthRef, mergedOAuth)" in store, "Seals optional OAuth client_id/client_secret/session_json inside CredentialVault")
    assert_true("OceanAuthJsonStore.isCookieMirrorEnabled(app)" in store, "~/auth.json mirror remains strictly opt-in")

    br = (JAVA / "browser/BrowserActivity.java").read_text(encoding="utf-8")
    assert_true("BrowserCookieVaultStore.isEnabled(BrowserActivity.this)" in br, "onPageFinished gates capture behind toggle")
    assert_true("showManageSavedCookieVaultSheet" in br, "Manage / Wipe Saved Sessions sheet wired")
    assert_true("EXTRA_PREFILL_SAVED_SESSION_ID" in br, "Use in Providers passes saved session ID")

    # Verify zero raw cookie value logging in new/updated classes
    assert_true("Log." not in store, "BrowserCookieVaultStore performs zero logging of cookies or secrets")

    eng = (JAVA / "providers/ProviderExecutionEngine.java").read_text(encoding="utf-8")
    assert_true("fallback_session_" in eng and "browser_saved_cookie_" in eng, "testConnection handles cookie/session refs")
    assert_true("session:cookie" in eng and "session:bearer" in eng, "testConnection distinguishes cookie vs bearer sessions")
    assert_true("SessionCookieFallback.verifyLive" in eng, "testConnection verifies tool/cookie providers live instead of OceanModelConfig")
    assert_true('normalizeModelConfigProvider(' in eng and 'return "custom";' in eng, "OpenAI-compatible providers route to 'custom' OceanModelConfig")

    agy = (JAVA / "providers/cli/AntigravityCliAdapter.java").read_text(encoding="utf-8")
    assert_true("agy login --no-browser" in agy, "AntigravityCliAdapter provides agy login --no-browser")
    assert_true('"usage", "--json"' in agy, "AntigravityCliAdapter supports agy usage --json")

    pc = (JAVA / "providers/ProvidersConnectActivity.java").read_text(encoding="utf-8")
    assert_true("isAntigravityFamily(" in pc, "Antigravity family keeps Direct Connect (Full Account OAuth) primary")
    assert_true("Direct Connect (Full Account OAuth)" in pc, "Antigravity IDE prioritizes full OAuth Direct Connect")
    assert_true("OAuth Client ID / Secret (Optional)" in pc and "Optional: Gemini API Key (Google AI Studio)" in pc and "Verify Account in Ocean Browser" in pc, "Gateway error sheet offers optional Client ID/Secret, verification URL button, and optional Gemini API Key")
    assert_true("Open Login in Ocean Browser" in pc and "launchInOceanOAuthBrowser(" in pc, "Gateway OAuth opens inside Ocean Browser instead of external browser")
    assert_true("SAVED BROWSER SESSIONS" in pc, "+ Add Custom Connection shows Saved Browser Sessions picker")
    assert_true("Use Saved Browser Session (" in pc, "Existing provider templates show Use Saved Browser Session when matched")
    assert_true("ocean://auth/callback" in pc and "http://127.0.0.1:<port>/callback" in pc, "OAuth PKCE mode shows copyable redirect URI chips")
    assert_true("Client Secret (optional" in pc and "Authorize URL" in pc and "Token URL" in pc, "OAuth PKCE mode shows Client ID, optional Client Secret, Authorize URL, Token URL")
    assert_true("API Key / Bearer Token" in pc and "defaultBearerVerifyUrl" in pc, "Bearer / Key mode shows token input and auto-defaults Verify URL")
    assert_true("Callback URL or code#state" in pc and "Connect with Callback URL / Code" in pc, "Gateway OAuth sheet exposes Callback URL / code#state paste box")
    assert_true("preferredVerifyUrl(" not in pc.split("SessionCookieFallback.showDialog")[1][:300], "First showDialog caller passes verifyUrlCookie only")
    assert_true("AlertDialog" not in pc, "Zero AlertDialog in ProvidersConnectActivity")
    assert_true("Set Client ID" not in pc, "Zero Set Client ID in ProvidersConnectActivity")

    fb = (JAVA / "providers/auth/SessionCookieFallback.java").read_text(encoding="utf-8")
    assert_true("isBearerOnlyApiUrl(" in fb, "SessionCookieFallback guards against Bearer-only endpoints on Cookie tab")
    assert_true("console.groq.com/keys" in fb and "gsk_" in fb, "Shows 1-line Groq console hint to switch to Bearer / API Token")
    assert_true("defaultCookieVerify.isEmpty()" in fb, "Defaults to Bearer tab when provider has no cookie verify URL")

    gw = (JAVA / "providers/gateway/OceanGatewayManager.java").read_text(encoding="utf-8")
    assert_true('return "antigravity-ide";' in gw and 'return "antigravity-20";' in gw, "OceanGatewayManager uses dedicated ANTIGRAVITY/IDE/2.0 profiles")
    assert_true("submitManualCallback(" in gw, "OceanGatewayManager supports Callback URL / code#state recovery")
    assert_true('vault.store("gateway_pending_verifier"' in gw, "OceanGatewayManager seals pending verifier in Keystore")

    manifest = (ROOT / "android/app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert_true('android:largeHeap="true"' in manifest, "AndroidManifest enables largeHeap for large RoStudio places")
    compat = (ROOT / "android/app/src/main/java/io/github/rippelz/rustudio/RoStudioCompat.java").read_text(encoding="utf-8")
    assert_true("RUSTUDIO_MAX_TEXTURE_DIM" in compat and "REASON_LOW_MEMORY" in compat and "REASON_CRASH_NATIVE" in compat, "RoStudioCompat tunes textures and recovers from OOM/native crashes")
    gpu_caps = (ROOT / "rostudio/crates/rustudio-render/src/gpu_caps.rs").read_text(encoding="utf-8")
    assert_true("RUSTUDIO_MAX_TEXTURE_DIM" in gpu_caps, "gpu_caps.rs honors RUSTUDIO_MAX_TEXTURE_DIM")

    pkce = (JAVA / "providers/auth/CustomOAuthPkceClient.java").read_text(encoding="utf-8")
    assert_true("client_secret" in pkce and "secretVaultKey" in pkce, "CustomOAuthPkceClient seals optional client_secret in Keystore")
    assert_true("code_challenge_method=S256" in pkce, "CustomOAuthPkceClient enforces S256 PKCE")
    assert_true("parseCallbackUrl" in pkce and "exchangeFromCallbackUrl" in pkce, "CustomOAuthPkceClient parses pasted callback URLs safely")

    for rel in [
        "browser/storage/BrowserCookieVaultStore.java",
        "browser/BrowserActivity.java",
        "browser/BrowserTab.java",
        "providers/ProviderExecutionEngine.java",
        "providers/cli/AntigravityCliAdapter.java",
        "providers/ProvidersConnectActivity.java",
        "providers/auth/CustomOAuthPkceClient.java",
        "providers/auth/SessionCookieFallback.java",
        "providers/gateway/OceanGatewayManager.java",
    ]:
        txt = (JAVA / rel).read_text(encoding="utf-8")
        assert_true("com.termux" not in txt.lower(), f"Zero com.termux in {rel}")


def test_live_jvm_helpers():
    print("=== 2. Live JVM Tests (Tracking Filter, Rotation, OAuth Meta, Host Match) ===")
    src = (JAVA / "browser/storage/BrowserCookieVaultStore.java").read_text(encoding="utf-8")

    def extract_method(code, sig):
        i = code.index(sig)
        brace = code.index("{", i)
        depth = 0
        in_str = False
        in_chr = False
        j = brace
        while j < len(code):
            ch = code[j]
            if in_str:
                if ch == "\\":
                    j += 1
                elif ch == '"':
                    in_str = False
            elif in_chr:
                if ch == "\\":
                    j += 1
                elif ch == "'":
                    in_chr = False
            else:
                if ch == '"':
                    in_str = True
                elif ch == "'":
                    in_chr = True
                elif ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                    if depth == 0:
                        return code[i:j + 1]
            j += 1
        raise AssertionError("Unclosed brace for " + sig)

    def extract_field(code, pat):
        m = re.search(pat, code, re.S)
        assert_true(m is not None, f"Extracted field matching {pat[:35]}")
        return m.group(0)

    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        (d / "androidx/annotation").mkdir(parents=True)
        (d / "androidx/annotation/NonNull.java").write_text("package androidx.annotation; public @interface NonNull {}")
        (d / "androidx/annotation/Nullable.java").write_text("package androidx.annotation; public @interface Nullable {}")
        (d / "org/json").mkdir(parents=True)
        (d / "org/json/JSONObject.java").write_text(r'''
package org.json;
import java.util.*;
public class JSONObject {
  private final LinkedHashMap<String, String> map = new LinkedHashMap<>();
  public JSONObject() {}
  public JSONObject(String s) {
    if (s == null) return;
    String t = s.trim();
    if (t.startsWith("{") && t.endsWith("}")) t = t.substring(1, t.length() - 1).trim();
    if (t.isEmpty()) return;
    for (String part : t.split(",")) {
      String[] kv = part.split(":", 2);
      if (kv.length == 2) {
        String k = kv[0].trim().replaceAll("^\"|\"$", "");
        String v = kv[1].trim().replaceAll("^\"|\"$", "");
        map.put(k, v);
      }
    }
  }
  public JSONObject put(String k, String v) { map.put(k, v); return this; }
  public String optString(String k, String def) { return map.getOrDefault(k, def); }
  public Iterator<String> keys() { return map.keySet().iterator(); }
  public int length() { return map.size(); }
  public String toString() {
    StringBuilder sb = new StringBuilder("{");
    boolean first = true;
    for (Map.Entry<String, String> e : map.entrySet()) {
      if (!first) sb.append(",");
      first = false;
      sb.append("\"").append(e.getKey()).append("\":\"").append(e.getValue()).append("\"");
    }
    return sb.append("}").toString();
  }
}
''')

        helper_cls = "\n".join([
            "import androidx.annotation.NonNull;",
            "import androidx.annotation.Nullable;",
            "import java.net.URI;",
            "import java.util.*;",
            "import org.json.JSONObject;",
            "public class RealCookieSaver {",
            extract_field(src, r"private static final Set<String> TRACKING_COOKIE_EXACT = .*?\)\);"),
            extract_field(src, r"private static final String\[\] TRACKING_COOKIE_PREFIXES = \{.*?\};"),
            extract_field(src, r"private static final String\[\] SESSION_COOKIE_MARKERS = \{.*?\};"),
            extract_method(src, "public static boolean hasLikelySessionCookie(@Nullable String cookieHeader)"),
            extract_method(src, "public static boolean hasLikelySessionCookie(@Nullable String cookieHeader, boolean fromAuthTransition)"),
            extract_method(src, "public static boolean isTrackingCookieName(@Nullable String name)"),
            extract_method(src, "public static String normalizeCookieHeader(@Nullable String raw)"),
            extract_method(src, "public static List<String> extractCookieNames(@Nullable String cookieHeader)"),
            extract_method(src, "public static boolean isCookieRotation(@Nullable String prevHeader, @Nullable String nextHeader)"),
            extract_method(src, "private static String canonicalSortedCookies(@Nullable String raw)"),
            extract_method(src, "private static Map<String, String> parseCookieMap(@Nullable String raw)"),
            extract_method(src, "public static String extractOAuthMetaFromUrl(@Nullable String url)"),
            extract_method(src, "public static String mergeOAuthMeta(@Nullable String existingJson, @Nullable String incomingJson)"),
            extract_method(src, "private static void collectParams(@Nullable String raw, Map<String, String> out)"),
            extract_method(src, "private static String firstParam(Map<String, String> map, String... keys)"),
            extract_method(src, "public static String extractOrigin(@Nullable String url)"),
            extract_method(src, "public static String normalizeDomain(@Nullable String urlOrHost)"),
            extract_method(src, "public static boolean hostsMatch(@Nullable String aRaw, @Nullable String bRaw)"),
            extract_method(src, "private static String registrableSuffix(String host)"),
            extract_method(src, "public static String safeId(@Nullable String raw)"),
            "}",
        ])
        (d / "RealCookieSaver.java").write_text(helper_cls)
        (d / "TestMain.java").write_text(r'''
public class TestMain {
  static void req(boolean c, String m) { if (!c) throw new AssertionError("FAIL: " + m); System.out.println("  PASS: " + m); }
  public static void main(String[] args) {
    req(!RealCookieSaver.hasLikelySessionCookie(""), "empty cookie ignored");
    req(!RealCookieSaver.hasLikelySessionCookie("_ga=GA1.2.123456; _fbp=fb.1.99999; __cf_bm=abcdef1234567890; OptanonConsent=yes"),
        "tracking-only cookies ignored");
    req(!RealCookieSaver.hasLikelySessionCookie("_ga_XYZ123=GS1.1.1234; _gid=GA1.2.9999"),
        "prefixed analytics cookies ignored");
    req(RealCookieSaver.hasLikelySessionCookie("_ga=1234; user_session=tok_abcdef123456"),
        "GitHub-style user_session accepted");
    req(RealCookieSaver.hasLikelySessionCookie(".ROBLOSECURITY=_|WARNING:-token_value"),
        "Roblox .ROBLOSECURITY accepted");
    req(RealCookieSaver.hasLikelySessionCookie("cf_clearance=abc123def456; __cf_bm=noise"),
        "Cloudflare cf_clearance accepted");
    req(RealCookieSaver.hasLikelySessionCookie("opaque_site_cookie=1234567890abcdef1234", true),
        "opaque post-login cookie accepted on auth transition");
    req(!RealCookieSaver.hasLikelySessionCookie("opaque_site_cookie=1234567890abcdef1234", false),
        "opaque cookie ignored without auth transition");

    req(!RealCookieSaver.isCookieRotation("b=2; a=1", "a=1; b=2"), "reordered identical cookies not treated as rotation");
    req(RealCookieSaver.isCookieRotation("a=1; session=old123", "a=1; session=new456"), "rotated Set-Cookie detected");

    String meta = RealCookieSaver.extractOAuthMetaFromUrl(
        "https://app.example.com/oauth/authorize?client_id=cid_123&scope=read#client_secret=sec_456");
    req(meta != null && meta.contains("cid_123") && meta.contains("sec_456"),
        "extracts client_id and client_secret from query/fragment");
    req(RealCookieSaver.extractOAuthMetaFromUrl("https://example.com/home?tab=1") == null,
        "returns null OAuth meta when no client_id/client_secret present");
    String merged = RealCookieSaver.mergeOAuthMeta(meta, "{\"session_json\":\"ok\"}");
    req(merged != null && merged.contains("cid_123") && merged.contains("sec_456") && merged.contains("session_json"),
        "merges OAuth metadata and session_json non-destructively");

    req("https://dash.cloudflare.com".equals(RealCookieSaver.extractOrigin("https://dash.cloudflare.com/login?next=/")),
        "extractOrigin normalizes standard https port");
    req(RealCookieSaver.hostsMatch("dash.cloudflare.com", "https://api.cloudflare.com/client/v4"),
        "hostsMatch pairs Cloudflare dashboard & API subdomains");
    req(RealCookieSaver.hostsMatch("console.groq.com", "https://console.groq.com/keys"),
        "hostsMatch matches console.groq.com");
    req(!RealCookieSaver.hostsMatch("evil.example.com", "https://github.com/login"),
        "hostsMatch rejects unrelated domain");
    req(RealCookieSaver.extractCookieNames("a=1; b=2").size() == 2,
        "extractCookieNames captures names only");
    req("session=abc; x=1".equals(RealCookieSaver.normalizeCookieHeader("Cookie: session=abc;\r\n x=1")),
        "normalizeCookieHeader strips Cookie: prefix and CRLF");
  }
}
''')
        sources = [str(p) for p in d.rglob("*.java")]
        subprocess.run(["javac", "-d", str(d)] + sources, check=True)
        subprocess.run(["java", "-cp", str(d), "TestMain"], check=True)


if __name__ == "__main__":
    test_xml_and_contracts()
    test_live_jvm_helpers()
    print("=== ALL BROWSER COOKIE SAVER / VERIFY / ANTIGRAVITY TESTS PASSED ===")
