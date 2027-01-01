# Ocean Studio Cloudflare MCP Relay

One-tap online HTTPS MCP `2025-03-26` endpoint backed by **Cloudflare Workers + SQLite Durable Objects** (WebSocket Hibernation API).

## Architecture
- **Android app** (`OceanMcpHostService`) opens an outbound TLS WebSocket to `wss://<relay>/ws/<sessionId>` with `Authorization: Bearer <token>`.
- **Durable Object** (`OceanMcpSession`) stores only the **SHA-256 hash** of the bearer token in SQLite storage.
- **External AIs** (Gemini, ChatGPT, Claude, MCP Inspector) POST JSON-RPC 2.0 to `https://<relay>/mcp/<sessionId>` with `Authorization: Bearer <token>`.
- **Stop & Revoke** calls `POST https://<relay>/api/sessions/<sessionId>/revoke`, closes the WebSocket, and wipes the token hash immediately.

## Deploy to your Cloudflare account
```bash
cd cloudflare-mcp-relay
npm install
npm test
npx wrangler deploy
```
Copy the printed `https://ocean-mcp-relay.<your-subdomain>.workers.dev` URL into **Remote MCP Server → Cloudflare Relay URL** inside Ocean Studio and tap **One-Tap Activate MCP Server**.
