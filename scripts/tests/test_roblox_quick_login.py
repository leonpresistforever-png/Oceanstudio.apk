#!/usr/bin/env python3
"""
Tests RobloxQuickLoginAdapter (Rustudio-Android Cross-Device Quick Sign-In flow)
against a real local loopback HTTP server simulating:
  1. /create returning 403 + x-csrf-token + WAF/guest Set-Cookie, then 200 {code, privateKey}
  2. /status rotating x-csrf-token and returning Validated
  3. /login exchanging AuthToken for Set-Cookie: .ROBLOSECURITY=...
  4. rblx-challenge-id failing fast with zero pointless CSRF retries
  5. Zero Termux leakage & zero AlertDialog in ProvidersConnectActivity
"""
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAVA = ROOT / "android/app/src/main/java/studio/ocean/app"

def test_static():
    src = (JAVA / "providers/auth/RobloxQuickLoginAdapter.java").read_text(encoding="utf-8")
    assert "com.termux" not in src.lower()
    assert "https://apis.roblox.com/auth-token-service/v1/login/create" in src
    assert "https://apis.roblox.com/auth-token-service/v1/login/status" in src
    assert "https://auth.roblox.com/v2/login" in src
    assert "https://www.roblox.com/crossdevicelogin/ConfirmCode" in src
    assert "rblx-challenge-id" in src
    assert "VAULT_PENDING_KEY" in src
    pc = (JAVA / "providers/ProvidersConnectActivity.java").read_text(encoding="utf-8")
    assert "AlertDialog" not in pc
    assert "showRobloxQuickLoginDialog" in pc
    print("  PASS: RobloxQuickLoginAdapter static & UI contracts")

def test_jvm_mock():
    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        (d / "org/json").mkdir(parents=True)
        (d / "org/json/JSONObject.java").write_text(r'''
package org.json;
import java.util.*;
public class JSONObject {
  private final Map<String, String> map = new LinkedHashMap<>();
  public JSONObject() {}
  public JSONObject(String s) {
    String t = s == null ? "" : s.trim();
    if (t.startsWith("{") && t.endsWith("}")) t = t.substring(1, t.length() - 1).trim();
    if (!t.isEmpty()) {
      for (String part : t.split(",")) {
        String[] kv = part.split(":", 2);
        if (kv.length == 2) {
          String k = kv[0].trim().replaceAll("^\"|\"$", "");
          String v = kv[1].trim().replaceAll("^\"|\"$", "");
          map.put(k, v);
        }
      }
    }
  }
  public JSONObject put(String k, Object v) { map.put(k, String.valueOf(v)); return this; }
  public String optString(String k, String def) { return map.getOrDefault(k, def); }
  public long optLong(String k, long def) { try { return Long.parseLong(map.get(k)); } catch (Exception e) { return def; } }
  public JSONArray optJSONArray(String k) { return null; }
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
        (d / "org/json/JSONArray.java").write_text(r'''
package org.json;
public class JSONArray {
  public int length() { return 0; }
  public JSONObject getJSONObject(int i) { return new JSONObject(); }
}
''')
        (d / "android/content").mkdir(parents=True)
        (d / "android/content/Context.java").write_text("package android.content; public class Context { public Context getApplicationContext(){return this;} }")
        (d / "androidx/annotation").mkdir(parents=True)
        (d / "androidx/annotation/NonNull.java").write_text("package androidx.annotation; public @interface NonNull {}")
        (d / "androidx/annotation/Nullable.java").write_text("package androidx.annotation; public @interface Nullable {}")
        (d / "studio/ocean/app/providers/state").mkdir(parents=True)
        (d / "studio/ocean/app/providers/state/CredentialVault.java").write_text("""
package studio.ocean.app.providers.state;
import android.content.Context;
public class CredentialVault {
  public CredentialVault(Context c) {}
  public boolean isAvailable() { return true; }
  public void store(String k, String v) {}
  public String retrieve(String k) { return null; }
  public void delete(String k) {}
}
""")
        # Copy real RobloxQuickLoginAdapter.java intact
        (d / "studio/ocean/app/providers/auth").mkdir(parents=True)
        (d / "studio/ocean/app/providers/auth/RobloxQuickLoginAdapter.java").write_text(
            (JAVA / "providers/auth/RobloxQuickLoginAdapter.java").read_text(encoding="utf-8")
        )
        (d / "QuickLoginTest.java").write_text(r'''
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import studio.ocean.app.providers.auth.RobloxQuickLoginAdapter;

public class QuickLoginTest {
  static void req(boolean c, String m) { if (!c) throw new AssertionError("FAIL: " + m); System.out.println("  PASS: " + m); }
  public static void main(String[] args) throws Exception {
    HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String base = "http://127.0.0.1:" + srv.getAddress().getPort();
    AtomicInteger chalHits = new AtomicInteger();

    srv.createContext("/create", ex -> {
      String csrf = ex.getRequestHeaders().getFirst("x-csrf-token");
      String ck = ex.getRequestHeaders().getFirst("Cookie");
      if (!"csrf-1".equals(csrf)) {
        ex.getResponseHeaders().add("x-csrf-token", "csrf-1");
        ex.getResponseHeaders().add("Set-Cookie", "GuestData=UserID=-99; Path=/");
        ex.getResponseHeaders().add("Set-Cookie", "__cf_bm=waf1; Path=/; HttpOnly");
        byte[] b = "{\"errors\":[]}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(403, b.length); ex.getResponseBody().write(b);
      } else if (ck == null || !ck.contains("GuestData=UserID=-99") || !ck.contains("__cf_bm=waf1")) {
        ex.sendResponseHeaders(403, -1);
      } else {
        byte[] b = "{\"code\":\"ABC999\",\"privateKey\":\"priv123\"}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b);
      }
      ex.close();
    });
    srv.createContext("/status", ex -> {
      if (!"csrf-2".equals(ex.getRequestHeaders().getFirst("x-csrf-token"))) {
        ex.getResponseHeaders().add("x-csrf-token", "csrf-2");
        ex.sendResponseHeaders(403, -1);
      } else {
        byte[] b = "{\"status\":\"Validated\"}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b);
      }
      ex.close();
    });
    srv.createContext("/login", ex -> {
      if (!"csrf-2".equals(ex.getRequestHeaders().getFirst("x-csrf-token"))) {
        ex.sendResponseHeaders(403, -1);
      } else {
        ex.getResponseHeaders().add("Set-Cookie", ".ROBLOSECURITY=_|WARNING:-fresh-session; Domain=.roblox.com; Path=/; HttpOnly");
        byte[] b = "{\"user\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b);
      }
      ex.close();
    });
    srv.createContext("/challenge", ex -> {
      chalHits.incrementAndGet();
      ex.getResponseHeaders().add("rblx-challenge-id", "chal-1");
      ex.getResponseHeaders().add("x-csrf-token", "ignored");
      byte[] b = "{\"errors\":[]}".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(403, b.length); ex.getResponseBody().write(b);
      ex.close();
    });
    srv.start();
    try {
      RobloxQuickLoginAdapter.PendingSession s = RobloxQuickLoginAdapter.startAt(base + "/create");
      req("ABC999".equals(s.code), "create handled 403 CSRF + WAF cookies and returned code ABC999");
      RobloxQuickLoginAdapter.StatusResult st = s.pollStatusAt(base + "/status");
      req(st.kind == RobloxQuickLoginAdapter.StatusKind.VALIDATED, "status handled CSRF rotation and returned VALIDATED");
      String cookie = s.exchangeForCookieAt(base + "/login");
      req(".ROBLOSECURITY=_|WARNING:-fresh-session".equals(cookie), "login exchanged AuthToken for dedicated .ROBLOSECURITY cookie");
      boolean threwChal = false;
      try { s.pollStatusAt(base + "/challenge"); } catch (IllegalStateException ex) {
        threwChal = ex.getMessage().contains("extra verification");
      }
      req(threwChal && chalHits.get() == 1, "rblx-challenge-id failed fast in 1 attempt (no CSRF retry loop)");
    } finally {
      srv.stop(0);
    }
  }
}
''')
        subprocess.run(["javac", "-d", str(d)] + [str(p) for p in d.rglob("*.java")], check=True)
        subprocess.run(["java", "-cp", str(d), "QuickLoginTest"], check=True)

if __name__ == "__main__":
    print("=== Testing RobloxQuickLoginAdapter (Rustudio Flow) ===")
    test_static()
    test_jvm_mock()
    print("=== ALL ROBLOX QUICK LOGIN TESTS PASSED ===")
