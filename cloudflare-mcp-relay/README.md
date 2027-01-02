# Ocean Studio Cloudflare MCP Relay

One-tap online HTTPS MCP `2025-03-26` endpoint backed by **Cloudflare Workers + SQLite Durable Objects** (WebSocket Hibernation API).

## Architecture
- **Android app** (`OceanMcpHostService`) opens an outbound TLS WebSocket to `wss://<relay>/ws/<sessionId>` with `Authorization: Bearer <token>`.
- **Durable Object** (`OceanMcpSession`) stores only the **SHA-256 hash** of the bearer token in SQLite storage.
- **External AIs** (Gemini, ChatGPT, Claude, MCP Inspector) POST JSON-RPC 2.0 to `https://<relay>/mcp/<sessionId>` with `Authorization: Bearer <token>`.
- **Stop & Revoke** calls `POST https://<relay>/api/sessions/<sessionId>/revoke`, closes the WebSocket, and wipes the token hash immediately.

## Live Deployment
- Relay URL: `https://ocean-mcp-relay.effectcraft-mcp.workers.dev`
- Health: `GET https://ocean-mcp-relay.effectcraft-mcp.workers.dev/health`
- Device WebSocket: `wss://ocean-mcp-relay.effectcraft-mcp.workers.dev/ws/<sessionId>`
- MCP Endpoint: `https://ocean-mcp-relay.effectcraft-mcp.workers.dev/mcp/<sessionId>`
- Session Status: `GET https://ocean-mcp-relay.effectcraft-mcp.workers.dev/api/sessions/<sessionId>/status`
- Revoke: `POST https://ocean-mcp-relay.effectcraft-mcp.workers.dev/api/sessions/<sessionId>/revoke`

## Deploy to your Cloudflare account
```bash
cd cloudflare-mcp-relay
npm install
npm run typecheck
npm test
npx wrangler deploy
```
This URL is pre-configured as the default inside **Ocean Studio → Remote MCP Server**. Tap **One-Tap Activate MCP Server (Cloudflare)** to start and copy your HTTPS MCP endpoint.
