#!/usr/bin/env python3
"""
Verification Suite: Built-In WebView Login, ProviderTemplateRegistry,
Cookie vs Bearer Live Verification (anti-false-positive), RoStudio X-CSRF-TOKEN,
Official MCP OAuth endpoints (Cloudflare/Vercel), Plugins Cleanup, and Loopback Gateway.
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

def test_plugins_cleanup():
    print("=== 1. PluginCenterActivity Cleanup ===")
    src = (JAVA / "PluginCenterActivity.java").read_text(encoding="utf-8")
    for bad in ['"cloudflare_mcp"', '"auth_json"', '"library"', '"viewport"', '"flare_vfx"', '"storage_access"']:
        assert_true(bad not in src, f"Built-in feature {bad} removed from PluginCenterActivity")
    assert_true("SessionCookieFallback" not in src, "Cookie fallback button removed from local built-in tools")
    assert_true('"terminal"' in src and '"python"' in src and '"git"' in src, "Legitimate local tool entries preserved")

def test_xml_and_contracts():
    print("=== 2. Layout XML & Source Contracts ===")
    ET.parse(ROOT / "android/app/src/main/res/layout/activity_browser.xml")
    print("  PASS: activity_browser.xml parses cleanly")
    ET.parse(ROOT / "android/app/src/main/res/layout/activity_providers_connect.xml")
    print("  PASS: activity_providers_connect.xml parses cleanly")

    fb = (JAVA / "providers/auth/SessionCookieFallback.java").read_text(encoding="utf-8")
    fb_code = re.sub(r"/\*.*?\*/|//[^\n]*", "", fb, flags=re.S)
    assert_true("ACTION_VIEW" not in fb_code, "SessionCookieFallback executable code does NOT fire ACTION_VIEW external browser")
    assert_true("createBrowserAuthIntent" in fb and "BrowserActivity.class" in fb, "Launches built-in BrowserActivity")
    assert_true("VERIFY_COOKIE_SESSION" in fb and "VERIFY_BEARER_API" in fb, "Distinguishes cookie_session vs bearer_api")
    assert_true("setInstanceFollowRedirects(false)" in fb, "Disables redirects during live verification")

    br = (JAVA / "browser/BrowserActivity.java").read_text(encoding="utf-8")
    assert_true("setAcceptCookie(true)" in br and "setAcceptThirdPartyCookies(webView, true)" in br, "WebView cookie acceptance enabled")
    assert_true("getCookie(" in br and "flush()" in br, "Reads and flushes cookies via CookieManager")
    assert_true("handleAuthPageFinished" in br, "Detects login completion inside onPageFinished")
    assert_true("saveEncryptedConnection" in br, "Seals captured session inside CredentialVault")
    assert_true("EXTRA_AUTH_VERIFY_JSON_KEY" in br and "EXTRA_AUTH_VERIFY_HTML_MARKER" in br, "Passes anti-false-positive identity markers")

    tr = (JAVA / "providers/ProviderTemplateRegistry.java").read_text(encoding="utf-8")
    assert_true("https://mcp.cloudflare.com/mcp" in tr, "Cloudflare official MCP OAuth endpoint registered")
    assert_true("https://mcp.vercel.com" in tr, "Vercel official MCP OAuth endpoint registered")
    assert_true("https://dash.cloudflare.com/api/v4" in tr, "Cloudflare cookie API uses dash.cloudflare.com/api/v4")
    assert_true("https://vercel.com/api" in tr, "Vercel cookie API uses vercel.com/api")
    assert_true("https://users.roblox.com/v1/users/authenticated" in tr, "Roblox cookie verifies JSON identity at users.roblox.com")
    assert_true("https://chatgpt.com/api/auth/session" in tr, "OpenAI web cookie checks /api/auth/session with user key")
    assert_true("SCOPE_COOKIE_ONLY" in tr and "SCOPE_BEARER_ONLY" in tr, "Tools gated by authScope (no cookie -> Bearer-only 401)")
    assert_true('m.put("antigravity_ide", new Template("antigravity_ide", "Google Antigravity IDE", AUTH_OAUTH_PKCE, "", "", "", ""' in tr,
                "Antigravity IDE never probes public marketing site as cookie auth")

    pc = (JAVA / "providers/ProvidersConnectActivity.java").read_text(encoding="utf-8")
    assert_true("+ Add Custom Connection" in pc, "Providers page exposes + Add Custom Connection builder")
    assert_true("buildToolsBlock" in pc, "Connected provider displays exposed MCP tools manifest")
    assert_true("openOfficialMcp" in pc, "Providers page wires Official Remote MCP OAuth 2.1 button")
    assert_true("AlertDialog" not in pc, "Zero AlertDialog in ProvidersConnectActivity")
    assert_true("Set Client ID" not in pc, "Zero Set Client ID dialogs in ProvidersConnectActivity")

    mcp = (JAVA / "mcp/OceanMcpHostService.java").read_text(encoding="utf-8")
    assert_true('"/callback"' in mcp, "Loopback server exposes /callback")
    assert_true('"/v1/models"' in mcp, "Loopback server exposes /v1/models")
    assert_true('"/v1/quota"' in mcp, "Loopback server exposes /v1/quota")
    assert_true('"/v1/chat/completions"' in mcp, "Loopback server exposes /v1/chat/completions")
    assert_true("X-CSRF-TOKEN" in mcp and "supportsCsrf" in mcp, "MCP tool runner supports RoStudio X-CSRF-TOKEN 403-challenge-retry")
    assert_true("recordRateLimitHeaders" in mcp, "MCP proxy captures real upstream rate-limit headers")
    assert_true('"listChanged", true' in mcp, "MCP server announces dynamic tools listChanged=true")
    assert_true("new JSONObject().put(\"error\", \"Invalid callback request\")" not in mcp,
                "Fixed unreported JSONException in handleLoopbackCallback catch block")

    for rel in ["providers/ProviderTemplateRegistry.java", "providers/ProviderRegistry.java",
                "providers/auth/SessionCookieFallback.java", "providers/auth/OceanAuthJsonStore.java",
                "browser/BrowserActivity.java", "mcp/OceanMcpHostService.java",
                "providers/ProvidersConnectActivity.java"]:
        txt = (JAVA / rel).read_text(encoding="utf-8")
        assert_true("com.termux" not in txt.lower(), f"Zero com.termux in {rel}")

def test_live_jvm_behavior():
    print("=== 3. Live JVM Verification (Cookie vs Bearer, Anti-False-Positive, Newline Strip, URL Match) ===")
    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        (d / "org/json").mkdir(parents=True)
        (d / "org/json/JSONObject.java").write_text("""
package org.json;
public class JSONObject {
  private final String raw;
  public JSONObject(String s) { this.raw = s == null ? "" : s.trim(); }
  public int length() { return raw.equals("{}") || raw.isEmpty() ? 0 : 1; }
  public boolean has(String k) { return raw.contains("\\"" + k + "\\""); }
  public boolean isNull(String k) { return raw.matches("(?s).*\\"" + k + "\\"\\\\s*:\\\\s*null.*"); }
  public boolean optBoolean(String k, boolean def) {
    if (raw.matches("(?s).*\\"" + k + "\\"\\\\s*:\\\\s*true.*")) return true;
    if (raw.matches("(?s).*\\"" + k + "\\"\\\\s*:\\\\s*false.*")) return false;
    return def;
  }
}
""")
        (d / "android/content").mkdir(parents=True)
        (d / "android/content/Context.java").write_text("package android.content; public class Context {}")
        (d / "android/content/SharedPreferences.java").write_text("package android.content; public class SharedPreferences {}")
        (d / "androidx/annotation").mkdir(parents=True)
        (d / "androidx/annotation/NonNull.java").write_text("package androidx.annotation; public @interface NonNull {}")
        (d / "androidx/annotation/Nullable.java").write_text("package androidx.annotation; public @interface Nullable {}")

        fb_src = (JAVA / "providers/auth/SessionCookieFallback.java").read_text(encoding="utf-8")
        tr_src = (JAVA / "providers/ProviderTemplateRegistry.java").read_text(encoding="utf-8")

        def extract_method(src, sig_start):
            i = src.index(sig_start)
            brace = src.index("{", i)
            depth = 0
            in_str = False
            in_chr = False
            j = brace
            while j < len(src):
                ch = src[j]
                if in_str:
                    if ch == "\\": j += 1
                    elif ch == '"': in_str = False
                elif in_chr:
                    if ch == "\\": j += 1
                    elif ch == "'": in_chr = False
                else:
                    if ch == '"': in_str = True
                    elif ch == "'": in_chr = True
                    elif ch == "{": depth += 1
                    elif ch == "}":
                        depth -= 1
                        if depth == 0:
                            return src[i:j+1]
                j += 1
            raise AssertionError("Unclosed brace for " + sig_start)

        markers_m = re.search(r"private static final String\[\] AUTH_PATH_MARKERS = \{.*?\};", tr_src, re.S)
        url_checker = "\n".join([
            "import java.net.URI; import java.util.Locale; import androidx.annotation.Nullable;",
            "public class RealUrlMatch {",
            markers_m.group(0),
            extract_method(tr_src, "public static boolean matchesSuccessUrl("),
            extract_method(tr_src, "public static boolean isAuthPath("),
            extract_method(tr_src, "private static String hostOf("),
            "}",
        ])
        (d / "RealUrlMatch.java").write_text(url_checker)

        p1 = re.search(r"private static final Pattern PASSWORD_INPUT_PATTERN\s*=.*?;", fb_src, re.S).group(0)
        p2 = re.search(r"private static final Pattern LOGIN_TITLE_PATTERN\s*=.*?;", fb_src, re.S).group(0)
        p3 = re.search(r"private static final Pattern LOGIN_FORM_ACTION_PATTERN\s*=.*?;", fb_src, re.S).group(0)
        probe_cls = "\n".join([
            "import java.io.*; import java.net.*; import java.nio.charset.StandardCharsets;",
            "import java.util.*; import java.util.regex.Pattern; import org.json.JSONObject;",
            "import androidx.annotation.NonNull; import androidx.annotation.Nullable;",
            "public class RealProbe {",
            "public static final class ProviderTemplateRegistry { public static final String VERIFY_COOKIE_SESSION = \"cookie_session\"; public static final String VERIFY_BEARER_API = \"bearer_api\"; }",
            "public static final class VerifyResult { public final boolean ok; public final int httpCode; public final String message; public VerifyResult(boolean ok,int c,String m){this.ok=ok;this.httpCode=c;this.message=m;} }",
            p1, p2, p3,
            extract_method(fb_src, "public static boolean looksLikeCookieHeader("),
            extract_method(fb_src, "public static String sanitizeCredential("),
            extract_method(fb_src, "public static String mergeCookies("),
            extract_method(fb_src, "public static VerifyResult verifyLive(String verifyUrl,\n"),
            extract_method(fb_src, "static boolean matchesHtmlMarker("),
            extract_method(fb_src, "static boolean isHtmlLoginPage("),
            extract_method(fb_src, "private static String readLimited("),
            "}",
        ])
        (d / "RealProbe.java").write_text(probe_cls)

        (d / "TestMain.java").write_text(r'''
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public class TestMain {
  static void req(boolean c, String m) { if (!c) throw new AssertionError("FAIL: " + m); System.out.println("  PASS: " + m); }
  public static void main(String[] args) throws Exception {
    req(!RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://github.com/login"), "github /login stays pending");
    req(!RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://github.com/sessions/two-factor"), "github 2FA stays pending");
    req(RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://github.com/settings/profile"), "github /settings/profile completes");
    req(RealUrlMatch.matchesSuccessUrl("https://vercel.com/login", "vercel.com", "https://vercel.com/api/v2/user", "https://vercel.com/dashboard"), "vercel /dashboard completes");
    req(RealUrlMatch.matchesSuccessUrl("https://www.roblox.com/login", "www.roblox.com", "https://users.roblox.com/v1/users/authenticated", "https://www.roblox.com/home"), "roblox /home completes");
    req(!RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://evil.example.com/settings/profile"), "foreign host rejected");

    String wrappedCookie = RealProbe.sanitizeCredential("Cookie: session=abc123;\n  cf_clearance=xyz789\r\n");
    req("session=abc123; cf_clearance=xyz789".equals(wrappedCookie), "strips Cookie: prefix and wrapped newlines");
    String wrappedBearer = RealProbe.sanitizeCredential("Authorization: Bearer ghp_1234\n5678abcd\r\n");
    req("Bearer ghp_12345678abcd".equals(wrappedBearer), "strips Authorization prefix and wrapped newlines in Bearer token");
    req(RealProbe.sanitizeCredential("session=abc\0def") == null, "rejects NUL byte");
    req(RealProbe.sanitizeCredential("short") == null, "rejects too-short secret");
    req("a=1; b=9; c=3".equals(RealProbe.mergeCookies("a=1; b=2", "b=9; c=3")), "merges CookieManager headers cleanly");

    HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = srv.getAddress().getPort();
    String base = "http://127.0.0.1:" + port;

    srv.createContext("/redir", ex -> { ex.getResponseHeaders().add("Location", "/login"); ex.sendResponseHeaders(302, -1); ex.close(); });
    srv.createContext("/empty-json", ex -> {
      byte[] b = "{}".getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
    });
    srv.createContext("/roblox-user", ex -> {
      String ck = ex.getRequestHeaders().getFirst("Cookie");
      if (ck != null && ck.contains(".ROBLOSECURITY=valid_rbx")) {
        byte[] b = "{\"id\":12345,\"name\":\"builder\"}".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b);
      } else { ex.sendResponseHeaders(401, -1); }
      ex.close();
    });
    srv.createContext("/github-profile", ex -> {
      String ck = ex.getRequestHeaders().getFirst("Cookie");
      String body = (ck != null && ck.contains("user_session=ok123"))
          ? "<html><head><meta name=\"user-login\" content=\"octocat\"></head><body>Profile</body></html>"
          : "<html><head><title>Profile</title></head><body>Public marketing page</body></html>";
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "text/html");
      ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
    });
    srv.createContext("/api-json", ex -> {
      String auth = ex.getRequestHeaders().getFirst("Authorization");
      byte[] b = ("Bearer tok_valid_12345".equals(auth) ? "{\"success\":true,\"result\":{\"id\":\"cf1\"}}" : "{\"success\":false,\"error\":\"unauth\"}").getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
    });
    srv.start();
    try {
      req(!RealProbe.verifyLive("", "session=valid123", "cookie_session", "", "").ok, "empty verifyUrl rejected honestly (Antigravity)");
      req(!RealProbe.verifyLive(base + "/redir", "session=valid123", "cookie_session", "", "").ok, "302 -> /login rejected");
      req(!RealProbe.verifyLive(base + "/empty-json", "session=valid123", "cookie_session", "user", "").ok, "ChatGPT unauth 200 {} rejected");
      req(RealProbe.verifyLive(base + "/roblox-user", ".ROBLOSECURITY=valid_rbx", "cookie_session", "id", "").ok, "Roblox authenticated JSON id accepted");
      req(!RealProbe.verifyLive(base + "/roblox-user", ".ROBLOSECURITY=bad_rbx", "cookie_session", "id", "").ok, "Roblox unauth 401 rejected");
      req(RealProbe.verifyLive(base + "/github-profile", "user_session=ok123", "cookie_session", "", "user-login").ok, "GitHub profile with user-login meta accepted");
      req(!RealProbe.verifyLive(base + "/github-profile", "user_session=nope", "cookie_session", "", "user-login").ok, "Public HTML lacking user-login meta rejected");
      req(RealProbe.verifyLive(base + "/api-json", "tok_valid_\n12345", "bearer_api", "result", "").ok, "valid Bearer token accepted with required key");
      req(!RealProbe.verifyLive(base + "/api-json", "tok_wrong_12345", "bearer_api", "result", "").ok, "JSON success=false rejected");
    } finally {
      srv.stop(0);
    }
  }
}
''')
        sources = [str(p) for p in d.rglob("*.java")]
        subprocess.run(["javac", "-d", str(d)] + sources, check=True)
        subprocess.run(["java", "-cp", str(d), "TestMain"], check=True)

if __name__ == "__main__":
    test_plugins_cleanup()
    test_xml_and_contracts()
    test_live_jvm_behavior()
    print("=== ALL WEBVIEW / TEMPLATE / ANTI-FALSE-POSITIVE TESTS PASSED ===")
