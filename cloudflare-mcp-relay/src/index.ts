import { DurableObject } from "cloudflare:workers";

export interface Env {
  OCEAN_MCP_SESSION: DurableObjectNamespace<OceanMcpSession>;
}

export const PROTOCOL_VERSION = "2025-03-26";
const SESSION_ID_RE = /^[A-Za-z0-9_-]{24,64}$/;
const RPC_TIMEOUT_MS = 55_000;
const MAX_BODY_BYTES = 16 * 1024 * 1024;

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "Authorization, Content-Type, Mcp-Session-Id, Accept",
  "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...CORS_HEADERS,
    },
  });
}

function extractBearer(request: Request): string {
  const header = request.headers.get("Authorization") ?? "";
  if (!header.startsWith("Bearer ")) return "";
  return header.slice(7).trim();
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

  private clearSession(): void {
    this.ctx.storage.sql.exec("DELETE FROM session_meta");
    for (const [id, entry] of this.pending.entries()) {
      clearTimeout(entry.timer);
      entry.resolve({
        status: 503,
        body: JSON.stringify({ error: "Ocean MCP session was revoked" }),
      });
      this.pending.delete(id);
    }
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

  async fetch(request: Request): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const kind = url.pathname.startsWith("/ws/")
      ? "ws"
      : url.pathname.startsWith("/mcp/")
      ? "mcp"
      : url.pathname.endsWith("/revoke")
      ? "revoke"
      : "unknown";

    if (kind === "ws") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return jsonResponse({ error: "Expected WebSocket upgrade" }, 426);
      }
      const token = extractBearer(request);
      if (token.length < 24) {
        return jsonResponse({ error: "Missing or weak Authorization: Bearer <token>" }, 401);
      }
      const incomingHash = await sha256Hex(token);
      const existingHash = this.getTokenHash();
      if (existingHash && !timingSafeEqualHex(existingHash, incomingHash)) {
        return jsonResponse({ error: "Session already bound to a different token" }, 401);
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

    if (kind === "revoke") {
      if (request.method !== "POST" && request.method !== "DELETE") {
        return jsonResponse({ error: "Use POST or DELETE to revoke" }, 405);
      }
      const token = extractBearer(request);
      const existingHash = this.getTokenHash();
      if (!existingHash || !token || !timingSafeEqualHex(existingHash, await sha256Hex(token))) {
        return jsonResponse({ error: "Unauthorized" }, 401);
      }
      this.clearSession();
      return jsonResponse({ ok: true, revoked: true });
    }

    if (kind === "mcp") {
      const token = extractBearer(request);
      const existingHash = this.getTokenHash();
      if (!existingHash || !token || !timingSafeEqualHex(existingHash, await sha256Hex(token))) {
        return jsonResponse({ error: "Unauthorized: provide Authorization: Bearer <token>" }, 401);
      }
      if (request.method === "DELETE") {
        return new Response(null, { status: 204, headers: CORS_HEADERS });
      }
      const ws = this.getActiveDeviceSocket();
      if (!ws) {
        return jsonResponse(
          {
            error:
              "Ocean Studio device is offline for this session. Tap One-Tap Activate MCP Server in the app.",
          },
          503
        );
      }

      let body = "";
      if (request.method === "POST") {
        const lenHeader = Number(request.headers.get("Content-Length") ?? "0");
        if (lenHeader > MAX_BODY_BYTES) {
          return jsonResponse({ error: "Request body too large" }, 413);
        }
        body = await request.text();
        if (body.length > MAX_BODY_BYTES) {
          return jsonResponse({ error: "Request body too large" }, 413);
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
        return new Response(null, { status: result.status, headers: CORS_HEADERS });
      }
      return new Response(result.body, {
        status: result.status,
        headers: {
          "Content-Type": "application/json",
          ...CORS_HEADERS,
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
      for (const [id, entry] of this.pending.entries()) {
        clearTimeout(entry.timer);
        entry.resolve({
          status: 503,
          body: JSON.stringify({ error: "Ocean Studio device disconnected" }),
        });
        this.pending.delete(id);
      }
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
        endpoints: {
          deviceWebSocket: "/ws/<sessionId>",
          mcpHttp: "/mcp/<sessionId>",
          revoke: "/api/sessions/<sessionId>/revoke",
        },
      });
    }

    const match = url.pathname.match(/^\/(?:ws|mcp|api\/sessions)\/([^/]+)(?:\/revoke)?$/);
    if (!match) {
      return jsonResponse(
        {
          error:
            "Routes: GET /health, WS /ws/<sessionId>, POST /mcp/<sessionId>, POST /api/sessions/<sessionId>/revoke",
        },
        404
      );
    }
    const sessionId = match[1];
    if (!SESSION_ID_RE.test(sessionId)) {
      return jsonResponse({ error: "Invalid session id format (24-64 URL-safe chars)" }, 400);
    }
    const stub = env.OCEAN_MCP_SESSION.getByName(sessionId);
    return stub.fetch(request);
  },
};
