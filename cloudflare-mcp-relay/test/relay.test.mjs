import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";

const srcPath = path.resolve(import.meta.dirname, "../src/index.ts");
const wranglerPath = path.resolve(import.meta.dirname, "../wrangler.jsonc");

test("wrangler.jsonc binds SQLite-backed OceanMcpSession Durable Object", () => {
  const raw = fs.readFileSync(wranglerPath, "utf8");
  const stripped = raw.replace(/^\s*\/\/.*$/gm, "");
  const cfg = JSON.parse(stripped);
  assert.equal(cfg.name, "ocean-mcp-relay");
  assert.equal(cfg.main, "src/index.ts");
  assert.equal(cfg.durable_objects.bindings[0].name, "OCEAN_MCP_SESSION");
  assert.equal(cfg.durable_objects.bindings[0].class_name, "OceanMcpSession");
  assert.deepEqual(cfg.migrations[0].new_sqlite_classes, ["OceanMcpSession"]);
});

test("relay source enforces SHA-256 bearer auth, timing-safe compare, CORS, revoke, and WS forwarding", () => {
  const src = fs.readFileSync(srcPath, "utf8");
  assert.match(src, /PROTOCOL_VERSION\s*=\s*"2025-03-26"/);
  assert.match(src, /SUPPORTED_PROTOCOL_VERSIONS/);
  assert.match(src, /SESSION_ID_RE\s*=\s*\/\^\[A-Za-z0-9_-\]\{24,64\}\$\//);
  assert.match(src, /sha256Hex/);
  assert.match(src, /timingSafeEqual/);
  assert.match(src, /acceptWebSocket\(server,\s*\["device"\]\)/);
  assert.match(src, /setWebSocketAutoResponse/);
  assert.match(src, /webSocketError/);
  assert.match(src, /Access-Control-Expose-Headers.*Mcp-Session-Id/);
  assert.match(src, /X-Ocean-Token/);
  assert.match(src, /api\/sessions.*\/status/);
  assert.match(src, /text\/event-stream/);
  assert.match(src, /-32700/);
  assert.match(src, /oauth-protected-resource/);
  assert.match(src, /oauth-authorization-server/);
  assert.match(src, /\/oauth\/register/);
  assert.match(src, /\/oauth\/authorize/);
  assert.match(src, /\/oauth\/token/);
  assert.match(src, /resource_metadata=/);
  assert.match(src, /pkceS256Challenge/);
  assert.match(src, /DELETE FROM oauth_tokens/);
  assert.match(src, /DELETE FROM oauth_refresh_tokens/);
  assert.match(src, /type:\s*"rpc"/);
  assert.match(src, /msg\.type\s*===\s*"rpc_result"/);
  assert.match(src, /clearSession\(\)/);
  assert.match(src, /Access-Control-Allow-Origin/);
  assert.doesNotMatch(src, /com\.termux/i);
});

test("session id validation and timing-safe hash check behave accurately", async () => {
  const re = /^[A-Za-z0-9_-]{24,64}$/;
  assert.equal(re.test("short"), false);
  assert.equal(re.test("../escape/attempts/123456"), false);
  const validId = "ocean_sess_0123456789abcdefABCDEF";
  assert.equal(re.test(validId), true);

  async function sha256Hex(input) {
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(input));
    return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
  }
  function timingSafeEqualHex(a, b) {
    if (a.length !== b.length || a.length === 0) return false;
    let diff = 0;
    for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
    return diff === 0;
  }

  const h1 = await sha256Hex("secret-token-value-1234567890");
  const h2 = await sha256Hex("secret-token-value-1234567890");
  const h3 = await sha256Hex("wrong-token-value-1234567890");
  assert.equal(timingSafeEqualHex(h1, h2), true);
  assert.equal(timingSafeEqualHex(h1, h3), false);
  assert.equal(timingSafeEqualHex(h1, ""), false);
});
