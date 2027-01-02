import { DurableObject } from "cloudflare:workers";

export interface Env {
  OCEAN_MCP_SESSION: DurableObjectNamespace<OceanMcpSession>;
}

export const PROTOCOL_VERSION = "2025-03-26";
export const SUPPORTED_PROTOCOL_VERSIONS = ["2025-06-18", "2025-03-26", "2024-11-05"];
const SESSION_ID_RE = /^[A-Za-z0-9_-]{24,64}$/;
const OAUTH_REGISTRY_DO_NAME = "__oauth_global_registry__";
const RPC_TIMEOUT_MS = 115_000;
const MAX_BODY_BYTES = 16 * 1024 * 1024;
const AUTH_CODE_TTL_MS = 5 * 60 * 1000;
const ACCESS_TOKEN_TTL_SEC = 24 * 60 * 60;
const REFRESH_TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const CSRF_COOKIE_NAME = "ocean_oauth_csrf";

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "Authorization, X-Ocean-Token, Content-Type, Mcp-Session-Id, Accept",
  "Access-Control-Expose-Headers": "Mcp-Session-Id, WWW-Authenticate",
  "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
};

function jsonResponse(body: unknown, status = 200, extraHeaders: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...CORS_HEADERS,
      ...extraHeaders,
    },
  });
}

function htmlResponse(html: string, status = 200, extraHeaders: Record<string, string> = {}): Response {
  return new Response(html, {
    status,
    headers: {
      "Content-Type": "text/html; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Frame-Options": "DENY",
      "Content-Security-Policy":
        "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' https: http:; base-uri 'none'",
      ...extraHeaders,
    },
  });
}

function wwwAuthHeader(origin: string, sessionId?: string): string {
  const metadataUrl = sessionId
    ? `${origin}/.well-known/oauth-protected-resource/mcp/${sessionId}`
    : `${origin}/.well-known/oauth-protected-resource`;
  return `Bearer realm="ocean-mcp", resource_metadata="${metadataUrl}", scope="mcp"`;
}

function extractToken(request: Request): string {
  const auth = request.headers.get("Authorization") ?? "";
  if (auth.startsWith("Bearer ")) {
    const bearer = auth.slice(7).trim();
    if (bearer) return bearer;
  }
  const alt = request.headers.get("X-Ocean-Token") ?? "";
  return alt.trim();
}

function parseBasicAuth(request: Request): { clientId: string; clientSecret: string } | null {
  const auth = request.headers.get("Authorization") ?? "";
  if (!auth.startsWith("Basic ")) return null;
  try {
    const decoded = atob(auth.slice(6).trim());
    const idx = decoded.indexOf(":");
    if (idx < 0) return null;
    return {
      clientId: decodeURIComponent(decoded.slice(0, idx)),
      clientSecret: decodeURIComponent(decoded.slice(idx + 1)),
    };
  } catch {
    return null;
  }
}

function parseCookie(request: Request, name: string): string {
  const header = request.headers.get("Cookie") ?? "";
  for (const part of header.split(";")) {
    const idx = part.indexOf("=");
    if (idx < 0) continue;
    if (part.slice(0, idx).trim() === name) {
      return part.slice(idx + 1).trim();
    }
  }
  return "";
}

function randomBase64Url(byteCount: number): string {
  const bytes = new Uint8Array(byteCount);
  crypto.getRandomValues(bytes);
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

async function sha256Bytes(input: string): Promise<Uint8Array> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return new Uint8Array(digest);
}

async function sha256Hex(input: string): Promise<string> {
  const digest = await sha256Bytes(input);
  return Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join("");
}

async function pkceS256Challenge(verifier: string): Promise<string> {
  const digest = await sha256Bytes(verifier);
  let binary = "";
  for (const b of digest) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length || a.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function extractSessionId(raw: string): string {
  const trimmed = raw.trim();
  if (SESSION_ID_RE.test(trimmed)) return trimmed;
  try {
    const u = new URL(trimmed);
    const m = u.pathname.match(/\/mcp\/([^/]+)\/?$/);
    if (m && SESSION_ID_RE.test(m[1])) return m[1];
  } catch {
    // Ignore non-URL input.
  }
  const m = trimmed.match(/\/mcp\/([A-Za-z0-9_-]{24,64})\/?$/);
  return m ? m[1] : "";
}

function extractSessionFromOAuthToken(token: string, prefix: "oat1" | "ort1"): string {
  const parts = token.split(".");
  if (parts.length !== 3 || parts[0] !== prefix) return "";
  return SESSION_ID_RE.test(parts[1]) ? parts[1] : "";
}

function isAllowedRedirectUri(raw: string): boolean {
  try {
    const u = new URL(raw);
    if (u.protocol === "https:") return true;
    if (u.protocol === "http:" && (u.hostname === "localhost" || u.hostname === "127.0.0.1")) {
      return true;
    }
    return false;
  } catch {
    return false;
  }
}

function renderAuthorizePage(opts: {
  clientName: string;
  clientId: string;
  redirectUri: string;
  state: string;
  scope: string;
  codeChallenge: string;
  codeChallengeMethod: string;
  resource: string;
  sessionId: string;
  csrfToken: string;
  error?: string;
}): string {
  const errorHtml = opts.error
    ? `<div class="err" role="alert">${escapeHtml(opts.error)}</div>`
    : "";
  const sessionNote = opts.sessionId
    ? `<div class="hint">Target session detected from URL.</div>`
    : `<div class="hint">Paste your active MCP URL or Session ID from Ocean Studio.</div>`;
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Authorize Ocean Studio MCP</title>
  <style>
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 20px;
      background: #0b0f11;
      color: #f1f5f7;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    }
    .card {
      width: 100%;
      max-width: 440px;
      background: #131a1e;
      border: 1px solid #212e34;
      border-radius: 18px;
      padding: 24px;
      box-shadow: 0 20px 50px rgba(0, 0, 0, 0.45);
    }
    .badge {
      display: inline-block;
      padding: 4px 10px;
      border-radius: 999px;
      background: #123029;
      color: #2ed4a7;
      font-size: 11px;
      font-weight: 700;
      letter-spacing: 0.06em;
      text-transform: uppercase;
      margin-bottom: 12px;
    }
    h1 { margin: 0 0 8px; font-size: 21px; }
    p { margin: 0 0 18px; font-size: 14px; line-height: 1.45; color: #9fb0ba; }
    strong { color: #f1f5f7; }
    label { display: block; font-size: 12px; font-weight: 600; margin: 14px 0 6px; color: #c7d3da; }
    input[type="text"], input[type="password"] {
      width: 100%;
      padding: 12px 13px;
      border-radius: 11px;
      border: 1px solid #2a3a42;
      background: #070a0c;
      color: #f1f5f7;
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 13px;
    }
    input:focus { outline: none; border-color: #2ed4a7; }
    .hint { margin-top: 5px; font-size: 12px; color: #7e909a; }
    .err {
      margin: 0 0 14px;
      padding: 10px 12px;
      border-radius: 10px;
      background: #36191b;
      border: 1px solid #7f2d32;
      color: #ffb3b8;
      font-size: 13px;
    }
    .actions { display: flex; gap: 10px; margin-top: 22px; }
    button {
      flex: 1;
      padding: 12px 14px;
      border-radius: 12px;
      font-size: 14px;
      font-weight: 700;
      cursor: pointer;
      border: 1px solid transparent;
    }
    .approve { background: #2ed4a7; color: #052019; }
    .cancel { background: #182227; color: #d5e0e6; border-color: #2b3b43; }
    .foot { margin-top: 16px; font-size: 12px; color: #7e909a; line-height: 1.4; }
  </style>
</head>
<body>
  <main class="card">
    <div class="badge">Ocean Studio · OAuth 2.1</div>
    <h1>Connect ${escapeHtml(opts.clientName || "AI Provider")}</h1>
    <p>Grant <strong>${escapeHtml(opts.clientName || opts.clientId)}</strong> access to your active Ocean Studio MCP server (scope: <strong>${escapeHtml(opts.scope || "mcp")}</strong>). You can revoke access anytime by tapping <strong>Stop &amp; Revoke</strong> in the app.</p>
    ${errorHtml}
    <form method="POST" action="/oauth/authorize">
      <input type="hidden" name="csrf" value="${escapeHtml(opts.csrfToken)}" />
      <input type="hidden" name="client_id" value="${escapeHtml(opts.clientId)}" />
      <input type="hidden" name="redirect_uri" value="${escapeHtml(opts.redirectUri)}" />
      <input type="hidden" name="state" value="${escapeHtml(opts.state)}" />
      <input type="hidden" name="scope" value="${escapeHtml(opts.scope)}" />
      <input type="hidden" name="code_challenge" value="${escapeHtml(opts.codeChallenge)}" />
      <input type="hidden" name="code_challenge_method" value="${escapeHtml(opts.codeChallengeMethod)}" />
      <input type="hidden" name="resource" value="${escapeHtml(opts.resource)}" />

      <label for="session_input">Ocean MCP URL or Session ID</label>
      <input id="session_input" name="session_input" type="text" required autocomplete="off"
        placeholder="https://ocean-mcp-relay.effectcraft-mcp.workers.dev/mcp/..."
        value="${escapeHtml(opts.sessionId || opts.resource)}" />
      ${sessionNote}

      <label for="bearer_token">Session Bearer Token (tap Copy Token in Ocean Studio)</label>
      <input id="bearer_token" name="bearer_token" type="password" required autocomplete="off"
        placeholder="Paste active Bearer Token" />
      <div class="hint">Verified against your session's SHA-256 hash. Never stored in plaintext.</div>

      <div class="actions">
        <button class="cancel" type="submit" name="decision" value="deny" formnovalidate>Cancel</button>
        <button class="approve" type="submit" name="decision" value="approve">Approve &amp; Connect</button>
      </div>
    </form>
    <div class="foot">Redirecting back to: <code>${escapeHtml(opts.redirectUri)}</code></div>
  </main>
</body>
</html>`;
}

interface PendingRpc {
  resolve: (result: { status: number; body: string }) => void;
  timer: ReturnType<typeof setTimeout>;
}

type OAuthClientRow = {
  client_id: string;
  client_secret_hash: string;
  client_name: string;
  redirect_uris_json: string;
  auth_method: string;
  created_at: number;
};

type OAuthCodeRow = {
  code_hash: string;
  client_id: string;
  redirect_uri: string;
  code_challenge: string;
  code_challenge_method: string;
  session_id: string;
  scope: string;
  expires_at: number;
};

/**
 * SQLite-backed Durable Object serving BOTH:
 * 1) Per-session Ocean Studio MCP relay instances (keyed by sessionId), storing ONLY SHA-256 hashes
 *    of the owner bearer token and any OAuth 2.1 access/refresh tokens issued for that session.
 * 2) The internal global OAuth 2.1 registry (keyed by __oauth_global_registry__), storing DCR clients
 *    and single-use short-lived PKCE authorization codes.
 */
export class OceanMcpSession extends DurableObject<Env> {
  private pending = new Map<string, PendingRpc>();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.ctx.blockConcurrencyWhile(async () => {
      this.ctx.storage.sql.exec(`
        CREATE TABLE IF NOT EXISTS session_meta (
          id INTEGER PRIMARY KEY CHECK (id = 1),
          token_hash TEXT NOT NULL,
          created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS oauth_tokens (
          token_hash TEXT PRIMARY KEY,
          client_id TEXT NOT NULL,
          scope TEXT NOT NULL,
          created_at INTEGER NOT NULL,
          expires_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS oauth_refresh_tokens (
          token_hash TEXT PRIMARY KEY,
          client_id TEXT NOT NULL,
          scope TEXT NOT NULL,
          created_at INTEGER NOT NULL,
          expires_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS oauth_clients (
          client_id TEXT PRIMARY KEY,
          client_secret_hash TEXT NOT NULL,
          client_name TEXT NOT NULL,
          redirect_uris_json TEXT NOT NULL,
          auth_method TEXT NOT NULL,
          created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS oauth_codes (
          code_hash TEXT PRIMARY KEY,
          client_id TEXT NOT NULL,
          redirect_uri TEXT NOT NULL,
          code_challenge TEXT NOT NULL,
          code_challenge_method TEXT NOT NULL,
          session_id TEXT NOT NULL,
          scope TEXT NOT NULL,
          expires_at INTEGER NOT NULL
        );
      `);
    });
    try {
      this.ctx.setWebSocketAutoResponse(
        new WebSocketRequestResponsePair('{"type":"ping"}', '{"type":"pong"}')
      );
    } catch {
      // Fallback handled in webSocketMessage when running in older runtimes.
    }
  }

  private getTokenHash(): string | null {
    const rows = this.ctx.storage.sql
      .exec<{ token_hash: string }>("SELECT token_hash FROM session_meta WHERE id = 1")
      .toArray();
    return rows.length > 0 ? rows[0].token_hash : null;
  }

  private setTokenHash(hash: string): void {
    this.ctx.storage.sql.exec(
      "INSERT OR REPLACE INTO session_meta (id, token_hash, created_at) VALUES (1, ?, ?)",
      hash,
      Date.now()
    );
  }

  private failAllPending(status: number, message: string): void {
    for (const [id, entry] of this.pending.entries()) {
      clearTimeout(entry.timer);
      entry.resolve({
        status,
        body: JSON.stringify({ error: message }),
      });
      this.pending.delete(id);
    }
  }

  private clearSession(): void {
    this.ctx.storage.sql.exec("DELETE FROM session_meta");
    this.ctx.storage.sql.exec("DELETE FROM oauth_tokens");
    this.ctx.storage.sql.exec("DELETE FROM oauth_refresh_tokens");
    this.failAllPending(503, "Ocean MCP session was revoked");
    for (const ws of this.ctx.getWebSockets("device")) {
      try {
        ws.close(1000, "Session revoked");
      } catch {
        // Ignore already-closed sockets.
      }
    }
  }

  private getActiveDeviceSocket(): WebSocket | null {
    const sockets = this.ctx.getWebSockets("device");
    for (let i = sockets.length - 1; i >= 0; i--) {
      if (sockets[i].readyState === WebSocket.OPEN) {
        return sockets[i];
      }
    }
    return null;
  }

  private async isOwnerToken(token: string): Promise<boolean> {
    const existingHash = this.getTokenHash();
    if (!existingHash || !token) return false;
    return timingSafeEqual(existingHash, await sha256Hex(token));
  }

  private async isAuthorizedForMcp(token: string): Promise<boolean> {
    if (!token) return false;
    if (await this.isOwnerToken(token)) return true;
    if (!token.startsWith("oat1.")) return false;
    const hash = await sha256Hex(token);
    const now = Date.now();
    this.ctx.storage.sql.exec("DELETE FROM oauth_tokens WHERE expires_at <= ?", now);
    const rows = this.ctx.storage.sql
      .exec<{ token_hash: string }>(
        "SELECT token_hash FROM oauth_tokens WHERE token_hash = ? AND expires_at > ?",
        hash,
        now
      )
      .toArray();
    return rows.length > 0 && timingSafeEqual(rows[0].token_hash, hash);
  }

  async fetch(request: Request): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const origin = url.origin;

    // ------------------------------------------------------------------
    // Internal RPC endpoints (never directly routable from public fetch)
    // ------------------------------------------------------------------
    if (url.pathname === "/internal/oauth/register-client" && request.method === "POST") {
      const data = (await request.json()) as {
        clientId: string;
        clientSecretHash: string;
        clientName: string;
        redirectUris: string[];
        authMethod: string;
      };
      this.ctx.storage.sql.exec(
        "INSERT INTO oauth_clients (client_id, client_secret_hash, client_name, redirect_uris_json, auth_method, created_at) VALUES (?, ?, ?, ?, ?, ?)",
        data.clientId,
        data.clientSecretHash,
        data.clientName,
        JSON.stringify(data.redirectUris),
        data.authMethod,
        Date.now()
      );
      return jsonResponse({ ok: true });
    }

    if (url.pathname === "/internal/oauth/get-client" && request.method === "POST") {
      const { clientId } = (await request.json()) as { clientId: string };
      const rows = this.ctx.storage.sql
        .exec<OAuthClientRow>("SELECT * FROM oauth_clients WHERE client_id = ?", clientId)
        .toArray();
      if (rows.length === 0) return jsonResponse({ found: false }, 404);
      const row = rows[0];
      return jsonResponse({
        found: true,
        client_id: row.client_id,
        client_secret_hash: row.client_secret_hash,
        client_name: row.client_name,
        redirect_uris: JSON.parse(row.redirect_uris_json),
        auth_method: row.auth_method,
      });
    }

    if (url.pathname === "/internal/oauth/store-code" && request.method === "POST") {
      const data = (await request.json()) as OAuthCodeRow;
      this.ctx.storage.sql.exec("DELETE FROM oauth_codes WHERE expires_at <= ?", Date.now());
      this.ctx.storage.sql.exec(
        "INSERT INTO oauth_codes (code_hash, client_id, redirect_uri, code_challenge, code_challenge_method, session_id, scope, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        data.code_hash,
        data.client_id,
        data.redirect_uri,
        data.code_challenge,
        data.code_challenge_method,
        data.session_id,
        data.scope,
        data.expires_at
      );
      return jsonResponse({ ok: true });
    }

    if (url.pathname === "/internal/oauth/consume-code" && request.method === "POST") {
      const { codeHash } = (await request.json()) as { codeHash: string };
      const now = Date.now();
      const rows = this.ctx.storage.sql
        .exec<OAuthCodeRow>("SELECT * FROM oauth_codes WHERE code_hash = ?", codeHash)
        .toArray();
      this.ctx.storage.sql.exec("DELETE FROM oauth_codes WHERE code_hash = ? OR expires_at <= ?", codeHash, now);
      if (rows.length === 0 || rows[0].expires_at <= now) {
        return jsonResponse({ found: false }, 404);
      }
      return jsonResponse({ found: true, code: rows[0] });
    }

    if (url.pathname === "/internal/oauth/verify-owner" && request.method === "POST") {
      const { token } = (await request.json()) as { token: string };
      const hasSession = this.getTokenHash() !== null;
      const authorized = hasSession && (await this.isOwnerToken(token));
      return jsonResponse({ ok: authorized, hasSession });
    }

    if (url.pathname === "/internal/oauth/issue" && request.method === "POST") {
      const { sessionId, clientId, scope } = (await request.json()) as {
        sessionId: string;
        clientId: string;
        scope: string;
      };
      if (this.getTokenHash() === null) {
        return jsonResponse({ error: "session_not_active" }, 400);
      }
      const now = Date.now();
      const accessToken = `oat1.${sessionId}.${randomBase64Url(24)}`;
      const refreshToken = `ort1.${sessionId}.${randomBase64Url(24)}`;
      this.ctx.storage.sql.exec(
        "INSERT INTO oauth_tokens (token_hash, client_id, scope, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
        await sha256Hex(accessToken),
        clientId,
        scope,
        now,
        now + ACCESS_TOKEN_TTL_SEC * 1000
      );
      this.ctx.storage.sql.exec(
        "INSERT INTO oauth_refresh_tokens (token_hash, client_id, scope, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
        await sha256Hex(refreshToken),
        clientId,
        scope,
        now,
        now + REFRESH_TOKEN_TTL_MS
      );
      return jsonResponse({
        access_token: accessToken,
        token_type: "Bearer",
        expires_in: ACCESS_TOKEN_TTL_SEC,
        refresh_token: refreshToken,
        scope,
      });
    }

    if (url.pathname === "/internal/oauth/refresh" && request.method === "POST") {
      const { sessionId, refreshToken, clientId } = (await request.json()) as {
        sessionId: string;
        refreshToken: string;
        clientId: string;
      };
      const now = Date.now();
      const oldHash = await sha256Hex(refreshToken);
      const rows = this.ctx.storage.sql
        .exec<{ token_hash: string; client_id: string; scope: string; expires_at: number }>(
          "SELECT token_hash, client_id, scope, expires_at FROM oauth_refresh_tokens WHERE token_hash = ?",
          oldHash
        )
        .toArray();
      if (
        rows.length === 0 ||
        rows[0].expires_at <= now ||
        (clientId && rows[0].client_id !== clientId) ||
        this.getTokenHash() === null
      ) {
        this.ctx.storage.sql.exec("DELETE FROM oauth_refresh_tokens WHERE token_hash = ? OR expires_at <= ?", oldHash, now);
        return jsonResponse({ error: "invalid_grant" }, 400);
      }
      const scope = rows[0].scope;
      const boundClient = rows[0].client_id;
      this.ctx.storage.sql.exec("DELETE FROM oauth_refresh_tokens WHERE token_hash = ?", oldHash);
      const accessToken = `oat1.${sessionId}.${randomBase64Url(24)}`;
      const nextRefresh = `ort1.${sessionId}.${randomBase64Url(24)}`;
      this.ctx.storage.sql.exec(
        "INSERT INTO oauth_tokens (token_hash, client_id, scope, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
        await sha256Hex(accessToken),
        boundClient,
        scope,
        now,
        now + ACCESS_TOKEN_TTL_SEC * 1000
      );
      this.ctx.storage.sql.exec(
        "INSERT INTO oauth_refresh_tokens (token_hash, client_id, scope, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
        await sha256Hex(nextRefresh),
        boundClient,
        scope,
        now,
        now + REFRESH_TOKEN_TTL_MS
      );
      return jsonResponse({
        access_token: accessToken,
        token_type: "Bearer",
        expires_in: ACCESS_TOKEN_TTL_SEC,
        refresh_token: nextRefresh,
        scope,
      });
    }

    // ------------------------------------------------------------------
    // Public per-session routes
    // ------------------------------------------------------------------
    const match = url.pathname.match(/^\/(ws|mcp|api\/sessions)\/([^/]+)(\/revoke|\/status)?\/?$/);
    if (!match) {
      return jsonResponse({ error: "Not found" }, 404);
    }
    const prefix = match[1];
    const sessionId = match[2];
    const suffix = match[3] ?? "";

    const sessionHeaders = { "Mcp-Session-Id": sessionId };
    const authChallenge = { "WWW-Authenticate": wwwAuthHeader(origin, sessionId) };

    if (prefix === "ws" && suffix === "") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return jsonResponse({ error: "Expected WebSocket upgrade" }, 426);
      }
      const token = extractToken(request);
      if (token.length < 24 || token.startsWith("oat1.") || token.startsWith("ort1.")) {
        return jsonResponse(
          { error: "Missing or invalid owner Authorization: Bearer <token>" },
          401,
          authChallenge
        );
      }
      const incomingHash = await sha256Hex(token);
      const existingHash = this.getTokenHash();
      if (existingHash && !timingSafeEqual(existingHash, incomingHash)) {
        return jsonResponse(
          { error: "Session already bound to a different token" },
          401,
          authChallenge
        );
      }
      this.setTokenHash(incomingHash);

      for (const old of this.ctx.getWebSockets("device")) {
        try {
          old.close(1000, "Replaced by newer connection");
        } catch {
          // Ignore close errors.
        }
      }

      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server, ["device"]);
      return new Response(null, { status: 101, webSocket: client });
    }

    if (prefix === "api/sessions" && suffix === "/status") {
      if (request.method !== "GET") {
        return jsonResponse({ error: "Use GET for session status" }, 405);
      }
      if (!(await this.isAuthorizedForMcp(extractToken(request)))) {
        return jsonResponse({ error: "Unauthorized" }, 401, authChallenge);
      }
      return jsonResponse(
        {
          ok: true,
          sessionId,
          deviceOnline: this.getActiveDeviceSocket() !== null,
          pendingRequests: this.pending.size,
          protocolVersion: PROTOCOL_VERSION,
        },
        200,
        sessionHeaders
      );
    }

    if (prefix === "api/sessions" && suffix === "/revoke") {
      if (request.method !== "POST" && request.method !== "DELETE") {
        return jsonResponse({ error: "Use POST or DELETE to revoke" }, 405);
      }
      if (!(await this.isOwnerToken(extractToken(request)))) {
        return jsonResponse({ error: "Unauthorized" }, 401, authChallenge);
      }
      this.clearSession();
      return jsonResponse({ ok: true, revoked: true }, 200, sessionHeaders);
    }

    if (prefix === "mcp" && suffix === "") {
      if (!(await this.isAuthorizedForMcp(extractToken(request)))) {
        return jsonResponse(
          { error: "Unauthorized: authenticate via OAuth 2.1 or provide Authorization: Bearer <token>" },
          401,
          authChallenge
        );
      }
      if (request.method === "DELETE") {
        return new Response(null, { status: 204, headers: { ...CORS_HEADERS, ...sessionHeaders } });
      }
      if (request.method === "GET") {
        const accept = request.headers.get("Accept") ?? "";
        if (accept.includes("text/event-stream")) {
          return jsonResponse(
            { error: "SSE event stream not offered on GET; send JSON-RPC 2.0 via POST." },
            405,
            { Allow: "POST, DELETE, OPTIONS", ...sessionHeaders }
          );
        }
      }
      const ws = this.getActiveDeviceSocket();
      if (!ws) {
        return jsonResponse(
          {
            error:
              "Ocean Studio device is offline for this session. Tap One-Tap Activate MCP Server in the app.",
          },
          503,
          sessionHeaders
        );
      }

      let body = "";
      if (request.method === "POST") {
        const lenHeader = Number(request.headers.get("Content-Length") ?? "0");
        if (Number.isFinite(lenHeader) && lenHeader > MAX_BODY_BYTES) {
          return jsonResponse({ error: "Request body too large" }, 413, sessionHeaders);
        }
        body = await request.text();
        if (body.length > MAX_BODY_BYTES) {
          return jsonResponse({ error: "Request body too large" }, 413, sessionHeaders);
        }
        const trimmed = body.trim();
        if (trimmed.length > 0) {
          try {
            JSON.parse(trimmed);
          } catch {
            return jsonResponse(
              { jsonrpc: "2.0", id: null, error: { code: -32700, message: "Parse error: invalid JSON" } },
              400,
              sessionHeaders
            );
          }
        }
      }

      const rpcId = crypto.randomUUID();
      const result = await new Promise<{ status: number; body: string }>((resolve) => {
        const timer = setTimeout(() => {
          this.pending.delete(rpcId);
          resolve({
            status: 504,
            body: JSON.stringify({ error: "Timed out waiting for Ocean Studio device response" }),
          });
        }, RPC_TIMEOUT_MS);
        this.pending.set(rpcId, { resolve, timer });
        try {
          ws.send(
            JSON.stringify({
              type: "rpc",
              rpcId,
              method: request.method,
              body,
            })
          );
        } catch {
          clearTimeout(timer);
          this.pending.delete(rpcId);
          resolve({
            status: 503,
            body: JSON.stringify({ error: "Device WebSocket disconnected" }),
          });
        }
      });

      if (result.status === 202 || result.status === 204) {
        return new Response(null, {
          status: result.status,
          headers: { ...CORS_HEADERS, ...sessionHeaders },
        });
      }
      return new Response(result.body, {
        status: result.status,
        headers: {
          "Content-Type": "application/json",
          ...CORS_HEADERS,
          ...sessionHeaders,
        },
      });
    }

    return jsonResponse({ error: "Not found" }, 404);
  }

  async webSocketMessage(ws: WebSocket, raw: string | ArrayBuffer): Promise<void> {
    const text = typeof raw === "string" ? raw : new TextDecoder().decode(raw);
    if (text === "ping") {
      ws.send("pong");
      return;
    }
    let msg: { type?: string; rpcId?: string; status?: number; body?: string };
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (msg.type === "ping") {
      ws.send(JSON.stringify({ type: "pong" }));
      return;
    }
    if (msg.type === "rpc_result" && typeof msg.rpcId === "string") {
      const entry = this.pending.get(msg.rpcId);
      if (!entry) return;
      clearTimeout(entry.timer);
      this.pending.delete(msg.rpcId);
      entry.resolve({
        status: typeof msg.status === "number" ? msg.status : 200,
        body: typeof msg.body === "string" ? msg.body : "{}",
      });
    }
  }

  async webSocketClose(ws: WebSocket, code: number, reason: string): Promise<void> {
    try {
      ws.close(code, reason);
    } catch {
      // Already closed.
    }
    if (!this.getActiveDeviceSocket()) {
      this.failAllPending(503, "Ocean Studio device disconnected");
    }
  }

  async webSocketError(ws: WebSocket): Promise<void> {
    try {
      ws.close(1011, "WebSocket error");
    } catch {
      // Already closed.
    }
    if (!this.getActiveDeviceSocket()) {
      this.failAllPending(503, "Ocean Studio device connection error");
    }
  }
}

async function registryPost<T = Record<string, unknown>>(
  env: Env,
  path: string,
  payload: unknown
): Promise<{ status: number; body: T }> {
  const stub = env.OCEAN_MCP_SESSION.getByName(OAUTH_REGISTRY_DO_NAME);
  const res = await stub.fetch(`https://internal${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  return { status: res.status, body: (await res.json()) as T };
}

async function sessionPost<T = Record<string, unknown>>(
  env: Env,
  sessionId: string,
  path: string,
  payload: unknown
): Promise<{ status: number; body: T }> {
  const stub = env.OCEAN_MCP_SESSION.getByName(sessionId);
  const res = await stub.fetch(`https://internal${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  return { status: res.status, body: (await res.json()) as T };
}

function redirectWithParams(baseUri: string, params: Record<string, string>): Response {
  const target = new URL(baseUri);
  for (const [k, v] of Object.entries(params)) {
    if (v) target.searchParams.set(k, v);
  }
  return Response.redirect(target.toString(), 302);
}

async function handleOAuthRegister(request: Request, env: Env): Promise<Response> {
  if (request.method !== "POST") {
    return jsonResponse({ error: "invalid_request", error_description: "Use POST" }, 405);
  }
  let payload: {
    client_name?: string;
    redirect_uris?: string[];
    token_endpoint_auth_method?: string;
    grant_types?: string[];
    response_types?: string[];
    scope?: string;
  };
  try {
    payload = await request.json();
  } catch {
    return jsonResponse({ error: "invalid_client_metadata", error_description: "Invalid JSON" }, 400);
  }

  const redirectUris = Array.isArray(payload.redirect_uris)
    ? payload.redirect_uris.filter((u) => typeof u === "string" && isAllowedRedirectUri(u))
    : [];
  if (redirectUris.length === 0) {
    return jsonResponse(
      { error: "invalid_redirect_uri", error_description: "Provide at least one valid HTTPS or localhost redirect_uri" },
      400
    );
  }

  const authMethod =
    payload.token_endpoint_auth_method === "client_secret_post" ||
    payload.token_endpoint_auth_method === "client_secret_basic"
      ? payload.token_endpoint_auth_method
      : "none";
  const clientId = `oc_cli_${randomBase64Url(16)}`;
  const clientSecret = authMethod === "none" ? "" : randomBase64Url(24);
  const clientSecretHash = clientSecret ? await sha256Hex(clientSecret) : "";
  const clientName = typeof payload.client_name === "string" && payload.client_name.trim()
    ? payload.client_name.trim().slice(0, 80)
    : "MCP Client";

  await registryPost(env, "/internal/oauth/register-client", {
    clientId,
    clientSecretHash,
    clientName,
    redirectUris,
    authMethod,
  });

  const responseBody: Record<string, unknown> = {
    client_id: clientId,
    client_id_issued_at: Math.floor(Date.now() / 1000),
    client_name: clientName,
    redirect_uris: redirectUris,
    grant_types: ["authorization_code", "refresh_token"],
    response_types: ["code"],
    token_endpoint_auth_method: authMethod,
    scope: typeof payload.scope === "string" && payload.scope.trim() ? payload.scope.trim() : "mcp",
  };
  if (clientSecret) {
    responseBody.client_secret = clientSecret;
    responseBody.client_secret_expires_at = 0;
  }
  return jsonResponse(responseBody, 201, { "Cache-Control": "no-store" });
}

interface ClientLookup {
  found: boolean;
  client_id?: string;
  client_secret_hash?: string;
  client_name?: string;
  redirect_uris?: string[];
  auth_method?: string;
}

async function handleOAuthAuthorizeGet(request: Request, env: Env): Promise<Response> {
  const url = new URL(request.url);
  const responseType = url.searchParams.get("response_type") ?? "";
  const clientId = url.searchParams.get("client_id") ?? "";
  const redirectUri = url.searchParams.get("redirect_uri") ?? "";
  const state = url.searchParams.get("state") ?? "";
  const scope = url.searchParams.get("scope") ?? "mcp";
  const codeChallenge = url.searchParams.get("code_challenge") ?? "";
  const codeChallengeMethod = url.searchParams.get("code_challenge_method") ?? "S256";
  const resource = url.searchParams.get("resource") ?? "";

  if (!clientId || !redirectUri) {
    return htmlResponse("<h1>Invalid OAuth request</h1><p>Missing client_id or redirect_uri.</p>", 400);
  }
  const clientRes = await registryPost<ClientLookup>(env, "/internal/oauth/get-client", { clientId });
  if (!clientRes.body.found || !Array.isArray(clientRes.body.redirect_uris)) {
    return htmlResponse("<h1>Unknown OAuth client</h1><p>Register first via /oauth/register.</p>", 400);
  }
  if (!clientRes.body.redirect_uris.includes(redirectUri)) {
    return htmlResponse("<h1>Invalid redirect_uri</h1><p>redirect_uri does not match client registration.</p>", 400);
  }
  if (responseType !== "code") {
    return redirectWithParams(redirectUri, {
      error: "unsupported_response_type",
      state,
      iss: url.origin,
    });
  }
  if (!codeChallenge || codeChallengeMethod !== "S256") {
    return redirectWithParams(redirectUri, {
      error: "invalid_request",
      error_description: "PKCE S256 code_challenge required",
      state,
      iss: url.origin,
    });
  }

  const csrfToken = randomBase64Url(18);
  const html = renderAuthorizePage({
    clientName: clientRes.body.client_name ?? "AI Provider",
    clientId,
    redirectUri,
    state,
    scope,
    codeChallenge,
    codeChallengeMethod,
    resource,
    sessionId: extractSessionId(resource),
    csrfToken,
  });
  return htmlResponse(html, 200, {
    "Set-Cookie": `${CSRF_COOKIE_NAME}=${csrfToken}; HttpOnly; Secure; SameSite=Lax; Path=/oauth/authorize; Max-Age=600`,
  });
}

async function handleOAuthAuthorizePost(request: Request, env: Env): Promise<Response> {
  const url = new URL(request.url);
  const form = await request.formData();
  const str = (k: string) => String(form.get(k) ?? "").trim();

  const csrf = str("csrf");
  const cookieCsrf = parseCookie(request, CSRF_COOKIE_NAME);
  const clientId = str("client_id");
  const redirectUri = str("redirect_uri");
  const state = str("state");
  const scope = str("scope") || "mcp";
  const codeChallenge = str("code_challenge");
  const codeChallengeMethod = str("code_challenge_method") || "S256";
  const resource = str("resource");
  const sessionInput = str("session_input");
  const bearerToken = str("bearer_token");
  const decision = str("decision");

  const clientRes = await registryPost<ClientLookup>(env, "/internal/oauth/get-client", { clientId });
  if (!clientRes.body.found || !Array.isArray(clientRes.body.redirect_uris) || !clientRes.body.redirect_uris.includes(redirectUri)) {
    return htmlResponse("<h1>Invalid OAuth client or redirect_uri</h1>", 400);
  }
  if (!csrf || !cookieCsrf || !timingSafeEqual(csrf, cookieCsrf)) {
    return htmlResponse("<h1>Invalid CSRF token</h1><p>Please restart the connection from your AI provider.</p>", 403);
  }
  if (decision === "deny") {
    return redirectWithParams(redirectUri, {
      error: "access_denied",
      state,
      iss: url.origin,
    });
  }

  const sessionId = extractSessionId(sessionInput || resource);
  const rerender = (error: string) => {
    const nextCsrf = randomBase64Url(18);
    return htmlResponse(
      renderAuthorizePage({
        clientName: clientRes.body.client_name ?? "AI Provider",
        clientId,
        redirectUri,
        state,
        scope,
        codeChallenge,
        codeChallengeMethod,
        resource,
        sessionId: sessionId || sessionInput,
        csrfToken: nextCsrf,
        error,
      }),
      400,
      {
        "Set-Cookie": `${CSRF_COOKIE_NAME}=${nextCsrf}; HttpOnly; Secure; SameSite=Lax; Path=/oauth/authorize; Max-Age=600`,
      }
    );
  };

  if (!sessionId) {
    return rerender("Invalid MCP URL or Session ID. Paste the full https://.../mcp/<sessionId> URL from Ocean Studio.");
  }
  if (bearerToken.length < 24) {
    return rerender("Paste the full Session Bearer Token from Ocean Studio (tap Copy Token).");
  }

  const verify = await sessionPost<{ ok: boolean; hasSession: boolean }>(
    env,
    sessionId,
    "/internal/oauth/verify-owner",
    { token: bearerToken }
  );
  if (!verify.body.hasSession) {
    return rerender("That session is offline. Tap One-Tap Activate MCP Server (Cloudflare) in Ocean Studio first.");
  }
  if (!verify.body.ok) {
    return rerender("Session Bearer Token does not match that active Ocean Studio session.");
  }

  const authCode = `oc_code_${randomBase64Url(24)}`;
  await registryPost(env, "/internal/oauth/store-code", {
    code_hash: await sha256Hex(authCode),
    client_id: clientId,
    redirect_uri: redirectUri,
    code_challenge: codeChallenge,
    code_challenge_method: codeChallengeMethod,
    session_id: sessionId,
    scope,
    expires_at: Date.now() + AUTH_CODE_TTL_MS,
  });

  const target = new URL(redirectUri);
  target.searchParams.set("code", authCode);
  if (state) target.searchParams.set("state", state);
  target.searchParams.set("iss", url.origin);
  return new Response(null, {
    status: 302,
    headers: {
      Location: target.toString(),
      "Set-Cookie": `${CSRF_COOKIE_NAME}=; HttpOnly; Secure; SameSite=Lax; Path=/oauth/authorize; Max-Age=0`,
    },
  });
}

async function handleOAuthToken(request: Request, env: Env): Promise<Response> {
  if (request.method !== "POST") {
    return jsonResponse({ error: "invalid_request", error_description: "Use POST" }, 405);
  }
  const ct = (request.headers.get("Content-Type") ?? "").toLowerCase();
  const params = new Map<string, string>();
  if (ct.includes("application/json")) {
    try {
      const obj = (await request.json()) as Record<string, unknown>;
      for (const [k, v] of Object.entries(obj)) {
        if (typeof v === "string") params.set(k, v.trim());
      }
    } catch {
      return jsonResponse({ error: "invalid_request" }, 400);
    }
  } else {
    const text = await request.text();
    for (const [k, v] of new URLSearchParams(text).entries()) {
      params.set(k, v.trim());
    }
  }

  const basic = parseBasicAuth(request);
  const clientId = basic?.clientId || params.get("client_id") || "";
  const clientSecret = basic?.clientSecret || params.get("client_secret") || "";
  const grantType = params.get("grant_type") || "";

  if (!clientId) {
    return jsonResponse({ error: "invalid_client", error_description: "Missing client_id" }, 401);
  }
  const clientRes = await registryPost<ClientLookup>(env, "/internal/oauth/get-client", { clientId });
  if (!clientRes.body.found) {
    return jsonResponse({ error: "invalid_client" }, 401);
  }
  if (clientRes.body.auth_method && clientRes.body.auth_method !== "none") {
    if (!clientSecret || !clientRes.body.client_secret_hash) {
      return jsonResponse({ error: "invalid_client" }, 401);
    }
    if (!timingSafeEqual(clientRes.body.client_secret_hash, await sha256Hex(clientSecret))) {
      return jsonResponse({ error: "invalid_client" }, 401);
    }
  }

  if (grantType === "authorization_code") {
    const code = params.get("code") || "";
    const redirectUri = params.get("redirect_uri") || "";
    const codeVerifier = params.get("code_verifier") || "";
    if (!code || !codeVerifier) {
      return jsonResponse({ error: "invalid_request", error_description: "Missing code or code_verifier" }, 400);
    }
    const consumed = await registryPost<{ found: boolean; code?: OAuthCodeRow }>(
      env,
      "/internal/oauth/consume-code",
      { codeHash: await sha256Hex(code) }
    );
    if (!consumed.body.found || !consumed.body.code) {
      return jsonResponse({ error: "invalid_grant", error_description: "Authorization code invalid or expired" }, 400);
    }
    const row = consumed.body.code;
    if (row.client_id !== clientId) {
      return jsonResponse({ error: "invalid_grant", error_description: "Client mismatch" }, 400);
    }
    if (redirectUri && row.redirect_uri !== redirectUri) {
      return jsonResponse({ error: "invalid_grant", error_description: "redirect_uri mismatch" }, 400);
    }
    if (row.code_challenge_method !== "S256") {
      return jsonResponse({ error: "invalid_grant", error_description: "Unsupported PKCE method" }, 400);
    }
    const computedChallenge = await pkceS256Challenge(codeVerifier);
    if (!timingSafeEqual(computedChallenge, row.code_challenge)) {
      return jsonResponse({ error: "invalid_grant", error_description: "PKCE verification failed" }, 400);
    }
    const issued = await sessionPost(env, row.session_id, "/internal/oauth/issue", {
      sessionId: row.session_id,
      clientId,
      scope: row.scope,
    });
    if (issued.status !== 200) {
      return jsonResponse({ error: "invalid_grant", error_description: "Ocean Studio session is no longer active" }, 400);
    }
    return jsonResponse(issued.body, 200, { "Cache-Control": "no-store", Pragma: "no-cache" });
  }

  if (grantType === "refresh_token") {
    const refreshToken = params.get("refresh_token") || "";
    const sessionId = extractSessionFromOAuthToken(refreshToken, "ort1");
    if (!refreshToken || !sessionId) {
      return jsonResponse({ error: "invalid_grant" }, 400);
    }
    const refreshed = await sessionPost(env, sessionId, "/internal/oauth/refresh", {
      sessionId,
      refreshToken,
      clientId,
    });
    if (refreshed.status !== 200) {
      return jsonResponse({ error: "invalid_grant", error_description: "Refresh token expired or revoked" }, 400);
    }
    return jsonResponse(refreshed.body, 200, { "Cache-Control": "no-store", Pragma: "no-cache" });
  }

  return jsonResponse({ error: "unsupported_grant_type" }, 400);
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }
    const url = new URL(request.url);
    const origin = url.origin;

    if (request.method === "GET" && (url.pathname === "/health" || url.pathname === "/")) {
      return jsonResponse({
        ok: true,
        service: "ocean-cloudflare-mcp-relay",
        protocolVersion: PROTOCOL_VERSION,
        supportedProtocolVersions: SUPPORTED_PROTOCOL_VERSIONS,
        oauthSupported: true,
        endpoints: {
          deviceWebSocket: "/ws/<sessionId>",
          mcpHttp: "/mcp/<sessionId>",
          sessionStatus: "/api/sessions/<sessionId>/status",
          revoke: "/api/sessions/<sessionId>/revoke",
          protectedResourceMetadata: "/.well-known/oauth-protected-resource",
          authorizationServerMetadata: "/.well-known/oauth-authorization-server",
          oauthRegister: "/oauth/register",
          oauthAuthorize: "/oauth/authorize",
          oauthToken: "/oauth/token",
        },
      });
    }

    // RFC 9728 OAuth 2.0 Protected Resource Metadata
    if (request.method === "GET") {
      if (url.pathname === "/.well-known/oauth-protected-resource" || url.pathname === "/.well-known/oauth-protected-resource/") {
        return jsonResponse({
          resource: origin,
          authorization_servers: [origin],
          bearer_methods_supported: ["header"],
          scopes_supported: ["mcp"],
        });
      }
      const prmMatch = url.pathname.match(/^\/\.well-known\/oauth-protected-resource\/mcp\/([^/]+)\/?$/);
      if (prmMatch && SESSION_ID_RE.test(prmMatch[1])) {
        return jsonResponse({
          resource: `${origin}/mcp/${prmMatch[1]}`,
          authorization_servers: [origin],
          bearer_methods_supported: ["header"],
          scopes_supported: ["mcp"],
        });
      }

      // RFC 8414 OAuth 2.0 Authorization Server Metadata (+ OpenID fallback)
      if (
        url.pathname === "/.well-known/oauth-authorization-server" ||
        url.pathname === "/.well-known/oauth-authorization-server/" ||
        url.pathname === "/.well-known/openid-configuration" ||
        /^\/\.well-known\/oauth-authorization-server\/mcp\/[^/]+\/?$/.test(url.pathname)
      ) {
        return jsonResponse({
          issuer: origin,
          authorization_endpoint: `${origin}/oauth/authorize`,
          token_endpoint: `${origin}/oauth/token`,
          registration_endpoint: `${origin}/oauth/register`,
          response_types_supported: ["code"],
          grant_types_supported: ["authorization_code", "refresh_token"],
          code_challenge_methods_supported: ["S256"],
          token_endpoint_auth_methods_supported: ["none", "client_secret_post", "client_secret_basic"],
          scopes_supported: ["mcp"],
          authorization_response_iss_parameter_supported: true,
        });
      }
    }

    // OAuth 2.1 endpoints
    if (url.pathname === "/oauth/register") return handleOAuthRegister(request, env);
    if (url.pathname === "/oauth/authorize") {
      if (request.method === "GET") return handleOAuthAuthorizeGet(request, env);
      if (request.method === "POST") return handleOAuthAuthorizePost(request, env);
      return jsonResponse({ error: "invalid_request" }, 405);
    }
    if (url.pathname === "/oauth/token") return handleOAuthToken(request, env);

    // Public per-session relay routes (/internal/* intentionally NOT routed here)
    const match = url.pathname.match(/^\/(ws|mcp|api\/sessions)\/([^/]+)(\/revoke|\/status)?\/?$/);
    if (!match || (match[1] !== "api/sessions" && match[3])) {
      return jsonResponse(
        {
          error:
            "Routes: GET /health, GET /.well-known/oauth-protected-resource, GET /.well-known/oauth-authorization-server, POST /oauth/register, GET|POST /oauth/authorize, POST /oauth/token, WS /ws/<sessionId>, POST /mcp/<sessionId>, GET /api/sessions/<sessionId>/status, POST /api/sessions/<sessionId>/revoke",
        },
        404
      );
    }
    const sessionId = match[2];
    if (!SESSION_ID_RE.test(sessionId)) {
      return jsonResponse({ error: "Invalid session id format (24-64 URL-safe chars)" }, 400);
    }
    const stub = env.OCEAN_MCP_SESSION.getByName(sessionId);
    return stub.fetch(request);
  },
};
