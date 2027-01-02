import { DurableObject } from "cloudflare:workers";

export interface Env {
  OCEAN_MCP_SESSION: DurableObjectNamespace<OceanMcpSession>;
}

export const PROTOCOL_VERSION = "2025-03-26";
export const SUPPORTED_PROTOCOL_VERSIONS = ["2025-06-18", "2025-03-26", "2024-11-05"];
const SESSION_ID_RE = /^[A-Za-z0-9_-]{24,64}$/;
const RPC_TIMEOUT_MS = 115_000;
const MAX_BODY_BYTES = 16 * 1024 * 1024;

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "Authorization, X-Ocean-Token, Content-Type, Mcp-Session-Id, Accept",
  "Access-Control-Expose-Headers": "Mcp-Session-Id",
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

function extractToken(request: Request): string {
  const auth = request.headers.get("Authorization") ?? "";
  if (auth.startsWith("Bearer ")) {
    const bearer = auth.slice(7).trim();
    if (bearer) return bearer;
  }
  const alt = request.headers.get("X-Ocean-Token") ?? "";
  return alt.trim();
}

async function sha256Hex(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

function timingSafeEqualHex(a: string, b: string): boolean {
  if (a.length !== b.length || a.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

interface PendingRpc {
  resolve: (result: { status: number; body: string }) => void;
  timer: ReturnType<typeof setTimeout>;
}

/**
 * One Durable Object per active Ocean Studio session.
 * Stores ONLY the SHA-256 hash of the session bearer token in SQLite storage
 * and relays MCP JSON-RPC 2.0 requests over a persistent outbound WebSocket
 * from the Android device (works behind CGNAT/mobile NAT with zero port forwards).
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
        )
      `);
    });
    try {
      this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('{"type":"ping"}', '{"type":"pong"}'));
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

  private async isAuthorized(token: string): Promise<boolean> {
    const existingHash = this.getTokenHash();
    if (!existingHash || !token) return false;
    return timingSafeEqualHex(existingHash, await sha256Hex(token));
  }

  async fetch(request: Request): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const match = url.pathname.match(/^\/(ws|mcp|api\/sessions)\/([^/]+)(\/revoke|\/status)?\/?$/);
    if (!match) {
      return jsonResponse({ error: "Not found" }, 404);
    }
    const prefix = match[1];
    const sessionId = match[2];
    const suffix = match[3] ?? "";

    const sessionHeaders = { "Mcp-Session-Id": sessionId };

    if (prefix === "ws" && suffix === "") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return jsonResponse({ error: "Expected WebSocket upgrade" }, 426);
      }
      const token = extractToken(request);
      if (token.length < 24) {
        return jsonResponse(
          { error: "Missing or weak Authorization: Bearer <token>" },
          401,
          { "WWW-Authenticate": 'Bearer realm="ocean-mcp"' }
        );
      }
      const incomingHash = await sha256Hex(token);
      const existingHash = this.getTokenHash();
      if (existingHash && !timingSafeEqualHex(existingHash, incomingHash)) {
        return jsonResponse(
          { error: "Session already bound to a different token" },
          401,
          { "WWW-Authenticate": 'Bearer realm="ocean-mcp"' }
        );
      }
      this.setTokenHash(incomingHash);

      // Replace any stale device socket for this session.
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
      if (!(await this.isAuthorized(extractToken(request)))) {
        return jsonResponse(
          { error: "Unauthorized" },
          401,
          { "WWW-Authenticate": 'Bearer realm="ocean-mcp"' }
        );
      }
      return jsonResponse({
        ok: true,
        sessionId,
        deviceOnline: this.getActiveDeviceSocket() !== null,
        pendingRequests: this.pending.size,
        protocolVersion: PROTOCOL_VERSION,
      }, 200, sessionHeaders);
    }

    if (prefix === "api/sessions" && suffix === "/revoke") {
      if (request.method !== "POST" && request.method !== "DELETE") {
        return jsonResponse({ error: "Use POST or DELETE to revoke" }, 405);
      }
      if (!(await this.isAuthorized(extractToken(request)))) {
        return jsonResponse(
          { error: "Unauthorized" },
          401,
          { "WWW-Authenticate": 'Bearer realm="ocean-mcp"' }
        );
      }
      this.clearSession();
      return jsonResponse({ ok: true, revoked: true }, 200, sessionHeaders);
    }

    if (prefix === "mcp" && suffix === "") {
      if (!(await this.isAuthorized(extractToken(request)))) {
        return jsonResponse(
          { error: "Unauthorized: provide Authorization: Bearer <token>" },
          401,
          { "WWW-Authenticate": 'Bearer realm="ocean-mcp"' }
        );
      }
      if (request.method === "DELETE") {
        return new Response(null, { status: 204, headers: { ...CORS_HEADERS, ...sessionHeaders } });
      }
      if (request.method === "GET") {
        const accept = request.headers.get("Accept") ?? "";
        if (accept.includes("text/event-stream")) {
          // Per MCP Streamable HTTP 2025-03-26: return 405 when server does not push unsolicited SSE streams.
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

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }
    const url = new URL(request.url);
    if (request.method === "GET" && (url.pathname === "/health" || url.pathname === "/")) {
      return jsonResponse({
        ok: true,
        service: "ocean-cloudflare-mcp-relay",
        protocolVersion: PROTOCOL_VERSION,
        supportedProtocolVersions: SUPPORTED_PROTOCOL_VERSIONS,
        endpoints: {
          deviceWebSocket: "/ws/<sessionId>",
          mcpHttp: "/mcp/<sessionId>",
          sessionStatus: "/api/sessions/<sessionId>/status",
          revoke: "/api/sessions/<sessionId>/revoke",
        },
      });
    }

    const match = url.pathname.match(/^\/(ws|mcp|api\/sessions)\/([^/]+)(\/revoke|\/status)?\/?$/);
    if (!match || (match[1] !== "api/sessions" && match[3])) {
      return jsonResponse(
        {
          error:
            "Routes: GET /health, WS /ws/<sessionId>, POST /mcp/<sessionId>, GET /api/sessions/<sessionId>/status, POST /api/sessions/<sessionId>/revoke",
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
