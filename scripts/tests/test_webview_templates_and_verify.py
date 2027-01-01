#!/usr/bin/env python3
"""
Verification Suite: Built-In WebView Login, ProviderTemplateRegistry,
Cookie vs Bearer Live Verification, Plugins Cleanup, and Loopback Gateway.
"""
import os
import re
import shutil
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

    pc = (JAVA / "providers/ProvidersConnectActivity.java").read_text(encoding="utf-8")
    assert_true("+ Add Custom Connection" in pc, "Providers page exposes + Add Custom Connection builder")
    assert_true("buildToolsBlock" in pc, "Connected provider displays exposed MCP tools manifest")
    assert_true("AlertDialog" not in pc, "Zero AlertDialog in ProvidersConnectActivity")
    assert_true("Set Client ID" not in pc, "Zero Set Client ID dialogs in ProvidersConnectActivity")

    mcp = (JAVA / "mcp/OceanMcpHostService.java").read_text(encoding="utf-8")
    assert_true('"/callback"' in mcp, "Loopback server exposes /callback")
    assert_true('"/v1/models"' in mcp, "Loopback server exposes /v1/models")
    assert_true('"/v1/chat/completions"' in mcp, "Loopback server exposes /v1/chat/completions")
    assert_true('"listChanged", true' in mcp, "MCP server announces dynamic tools listChanged=true")
    assert_true("listConnectedTools" in mcp, "MCP server appends connected provider tools")

    # Zero Termux leakage in new/touched files
    for rel in ["providers/ProviderTemplateRegistry.java", "providers/auth/SessionCookieFallback.java",
                "providers/auth/OceanAuthJsonStore.java", "browser/BrowserActivity.java",
                "mcp/OceanMcpHostService.java", "providers/ProvidersConnectActivity.java"]:
        txt = (JAVA / rel).read_text(encoding="utf-8")
        assert_true("com.termux" not in txt.lower(), f"Zero com.termux in {rel}")

def test_live_jvm_behavior():
    print("=== 3. Live JVM Verification (Cookie vs Bearer, Newline Strip, URL Match) ===")
    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        # Compile minimal org.json + android stubs to run the REAL ProviderTemplateRegistry URL matcher
        # and SessionCookieFallback sanitize/merge/verifyLive logic over a real local HttpServer!
        (d / "org/json").mkdir(parents=True)
        (d / "org/json/JSONObject.java").write_text("""
package org.json;
public class JSONObject {
  private final String raw;
  public JSONObject(String s) { this.raw = s == null ? "" : s; }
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

        # Extract pure-JVM logic from real SessionCookieFallback & ProviderTemplateRegistry
        fb_src = (JAVA / "providers/auth/SessionCookieFallback.java").read_text(encoding="utf-8")
        tr_src = (JAVA / "providers/ProviderTemplateRegistry.java").read_text(encoding="utf-8")

        # Pull real AUTH_PATH_MARKERS + isAuthPath + matchesSuccessUrl + hostOf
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
        assert_true(markers_m is not None, "Extracted AUTH_PATH_MARKERS from real ProviderTemplateRegistry")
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
            extract_method(fb_src, "public static VerifyResult verifyLive(String verifyUrl, String credential, @Nullable String verifyMethod)"),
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
    // URL completion detection
    req(!RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://github.com/login"), "github /login stays pending");
    req(!RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://github.com/sessions/two-factor"), "github 2FA stays pending");
    req(RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://github.com/settings/profile"), "github /settings/profile completes");
    req(!RealUrlMatch.matchesSuccessUrl("https://dash.cloudflare.com/login", "dash.cloudflare.com", "https://dash.cloudflare.com/", "https://dash.cloudflare.com/login"), "cloudflare /login stays pending");
    req(RealUrlMatch.matchesSuccessUrl("https://dash.cloudflare.com/login", "dash.cloudflare.com", "https://dash.cloudflare.com/", "https://dash.cloudflare.com/abc123/home"), "cloudflare /abc123/home completes");
    req(!RealUrlMatch.matchesSuccessUrl("https://github.com/login", "github.com", "https://github.com/settings/profile", "https://evil.example.com/settings/profile"), "foreign host rejected");

    // Sanitization & newline stripping
    String wrappedCookie = RealProbe.sanitizeCredential("Cookie: session=abc123;\n  cf_clearance=xyz789\r\n");
    req("session=abc123; cf_clearance=xyz789".equals(wrappedCookie), "strips Cookie: prefix and wrapped newlines: " + wrappedCookie);
    String wrappedBearer = RealProbe.sanitizeCredential("Authorization: Bearer ghp_1234\n5678abcd\r\n");
    req("Bearer ghp_12345678abcd".equals(wrappedBearer), "strips Authorization prefix and wrapped newlines in Bearer token");
    req(RealProbe.sanitizeCredential("session=abc\0def") == null, "rejects NUL byte");
    req(RealProbe.sanitizeCredential("short") == null, "rejects too-short secret");
    String merged = RealProbe.mergeCookies("a=1; b=2", "b=9; c=3");
    req("a=1; b=9; c=3".equals(merged), "merges CookieManager headers cleanly: " + merged);

    // Real local loopback HTTP server testing cookie_session vs bearer_api
    HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = srv.getAddress().getPort();
    String base = "http://127.0.0.1:" + port;

    srv.createContext("/redir", ex -> {
      ex.getResponseHeaders().add("Location", "/login");
      ex.sendResponseHeaders(302, -1);
      ex.close();
    });
    srv.createContext("/login-html", ex -> {
      byte[] b = "<html><title>Sign in</title><form action='/login'><input type='password'/></form></html>".getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "text/html");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    srv.createContext("/authed-html", ex -> {
      String ck = ex.getRequestHeaders().getFirst("Cookie");
      String body = (ck != null && ck.contains("session=valid123")) ? "<html><title>Profile</title><h1>Welcome</h1></html>" : "<html><title>Sign in</title></html>";
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "text/html");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    srv.createContext("/api-json", ex -> {
      String auth = ex.getRequestHeaders().getFirst("Authorization");
      if ("Bearer tok_valid_12345".equals(auth)) {
        byte[] b = "{\"success\":true,\"login\":\"ocean\"}".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
      } else {
        byte[] b = "{\"success\":false,\"error\":\"unauth\"}".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
      }
      ex.close();
    });
    srv.start();
    try {
      req(!RealProbe.verifyLive(base + "/redir", "session=valid123", "cookie_session").ok, "302 -> /login rejected");
      req(!RealProbe.verifyLive(base + "/login-html", "session=valid123", "cookie_session").ok, "HTML password login form rejected");
      req(RealProbe.verifyLive(base + "/authed-html", "session=valid123;\n theme=dark", "cookie_session").ok, "authenticated HTML accepted under cookie_session with wrapped newlines");
      req(!RealProbe.verifyLive(base + "/authed-html", "tok_valid_12345", "bearer_api").ok, "HTML rejected under bearer_api");
      req(RealProbe.verifyLive(base + "/api-json", "tok_valid_\n12345", "bearer_api").ok, "valid Bearer token accepted on JSON endpoint");
      req(!RealProbe.verifyLive(base + "/api-json", "tok_wrong_12345", "bearer_api").ok, "JSON success=false rejected");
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
    print("=== ALL WEBVIEW / TEMPLATE / VERIFICATION TESTS PASSED ===")
