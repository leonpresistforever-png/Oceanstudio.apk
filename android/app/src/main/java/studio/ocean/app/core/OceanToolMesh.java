package studio.ocean.app.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.OceanConnectedToolBridge;
import studio.ocean.app.OceanPaths;
import studio.ocean.app.agents.AgentProfile;
import studio.ocean.app.library.OceanLibraryStore;
import studio.ocean.app.mcp.McpClientManager;
import studio.ocean.app.mcp.McpServerConfig;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.state.ProviderConnectionStore;
import studio.ocean.app.render.OceanViewportActivity;
import studio.ocean.app.rostudio.RoStudioBridge;

/**
 * ToolMesh: Ocean's single, permission-aware tool registry & execution gateway.
 * Reuses OceanFlareRunner, OceanLibraryStore, OceanViewportActivity, RoStudioBridge,
 * OceanConnectedToolBridge, OceanMemoryStore, and McpClientManager with zero duplication.
 *
 * Every execution checks:
 *  1. Global user permission (ocean_toolmesh_prefs)
 *  2. AgentProfile enabled state, role permissionLevel (read_only blocks mutations),
 *     explicit deniedTools (always wins), and allowedTools allowlist.
 * Logs every outcome (including denials and duration, redacted) to OceanMemoryStore.
 */
public final class OceanToolMesh {
    public static final String PREFS = "ocean_toolmesh_prefs";
    private static final Pattern SAFE_PKG_NAME = Pattern.compile("[a-z0-9][a-z0-9+.-]{0,63}");

    public static final class ToolSpec {
        public final String id;
        public final String name;
        public final String category;
        public final String module;
        public final String version;
        public final String description;
        public final boolean mutating;
        public final boolean available;
        public final String healthNote;
        public final int timeoutSeconds;
        public final JSONObject inputSchema;

        public ToolSpec(String id, String name, String category, String module, String version,
                        String description, boolean mutating, boolean available,
                        String healthNote, int timeoutSeconds, JSONObject inputSchema) {
            this.id = id;
            this.name = name;
            this.category = category;
            this.module = module;
            this.version = version;
            this.description = description;
            this.mutating = mutating;
            this.available = available;
            this.healthNote = healthNote;
            this.timeoutSeconds = timeoutSeconds;
            this.inputSchema = inputSchema;
        }

        public JSONObject toDeclaration() throws Exception {
            return new JSONObject()
                    .put("name", id)
                    .put("description", "[" + category + "] " + description)
                    .put("parameters", inputSchema);
        }

        public JSONObject toMetadataJson() throws Exception {
            return new JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("category", category)
                    .put("module", module)
                    .put("version", version)
                    .put("description", description)
                    .put("mutating", mutating)
                    .put("available", available)
                    .put("healthNote", healthNote)
                    .put("timeoutSeconds", timeoutSeconds);
        }
    }

    private OceanToolMesh() {}

    public static boolean isGloballyAllowed(@NonNull Context ctx, @NonNull String toolId) {
        SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getBoolean("allow_" + toolId, true);
    }

    public static void setGloballyAllowed(@NonNull Context ctx, @NonNull String toolId, boolean allowed) {
        ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("allow_" + toolId, allowed).apply();
        OceanEventBus.get().emit(OceanEventBus.Topic.TOOLS_CHANGED, toolId);
    }

    public static boolean isPermitted(@NonNull Context ctx, @Nullable AgentProfile agent, @NonNull String toolId, boolean mutating) {
        if (!isGloballyAllowed(ctx, toolId)) return false;
        if (agent == null) return true;
        return agent.isToolAllowedByProfile(toolId, mutating);
    }

    @NonNull
    public static List<ToolSpec> catalog(@NonNull Context ctx, @NonNull McpClientManager mcpClient) {
        List<ToolSpec> list = new ArrayList<>();
        OceanPaths paths = new OceanPaths(ctx);
        boolean pyReady = new File(paths.prefix(), "bin/python3").isFile() || new File(paths.prefix(), "bin/python").isFile();
        boolean flareReady = new File(paths.home(), ".ocean-flare/flare_engine.py").isFile() || pyReady;
        boolean aptReady = new File(paths.prefix(), "bin/apt-cache").isFile();
        boolean rostudioReachable = false; // Checked lazily during tool call to avoid blocking UI thread.

        try {
            // 1. Ocean-Flare VFX & Asset Generation (real flare_engine.py via OceanFlareRunner)
            list.add(new ToolSpec("flare_bake_texture", "Flare Bake Texture", "ocean_flare", "OceanFlareRunner", "1.0",
                    "Bake transparent RGBA PNG VFX decal or 4x4 flipbook via Ocean-Flare and save versioned asset to Library.",
                    true, flareReady, pyReady ? "Python 3 ready" : "Requires: pkg install -y python", 120,
                    schema(new JSONObject()
                                    .put("type", str("Effect type (e.g. slash, spark, ring, burst, beam, smoke, flipbook)."))
                                    .put("size", integer("PNG dimension 64-1024 (default 512)."))
                                    .put("color", str("Primary hex color (default #8B5CF6)."))
                                    .put("core", str("Core hex color (default #FFFFFF)."))
                                    .put("seed", integer("Random seed (default 1)."))
                                    .put("name", str("Optional display name in Library."))
                                    .put("save_to_library", bool("Save versioned output to Ocean Asset Library (default true).")),
                            "type")));

            list.add(new ToolSpec("flare_bake_mesh", "Flare Bake 3D Mesh", "ocean_flare", "OceanFlareRunner", "1.0",
                    "Bake procedural 3D VFX mesh (.glb or .obj) via Ocean-Flare and save versioned asset to Library.",
                    true, flareReady, pyReady ? "Python 3 ready" : "Requires: pkg install -y python", 120,
                    schema(new JSONObject()
                                    .put("shape", str("Mesh shape (e.g. ribbon, slash_arc, ring, cone, spiral, shockwave)."))
                                    .put("format", str("glb or obj (default glb)."))
                                    .put("twist", num("Twist angle in degrees (default 45)."))
                                    .put("segments", integer("Segment count (default 48)."))
                                    .put("color", str("Hex color (default #8B5CF6)."))
                                    .put("name", str("Optional Library display name.")),
                            "shape")));

            list.add(new ToolSpec("flare_alpha", "Flare Alpha Extract", "ocean_flare", "OceanFlareRunner", "1.0",
                    "Extract transparent alpha channel from a black-background PNG inside Ocean workspace.",
                    true, flareReady, pyReady ? "Python 3 ready" : "Requires: pkg install -y python", 120,
                    schema(new JSONObject()
                                    .put("input", str("Input PNG path inside Ocean home."))
                                    .put("output", str("Output PNG path inside Ocean home."))
                                    .put("threshold", num("Black threshold 0-1 (default 0.04)."))
                                    .put("boost", num("Alpha boost multiplier (default 1.25).")),
                            "input", "output")));

            list.add(new ToolSpec("flare_luau", "Flare Luau VFX Script", "ocean_flare", "OceanFlareRunner", "1.0",
                    "Generate layered Roblox Studio Luau VFX assembly script referencing textures/meshes and save to Library.",
                    true, flareReady, pyReady ? "Python 3 ready" : "Requires: pkg install -y python", 120,
                    schema(new JSONObject()
                                    .put("name", str("Effect name."))
                                    .put("texture_id", str("Texture rbxassetid://... or placeholder 0."))
                                    .put("mesh_id", str("Mesh rbxassetid://... or placeholder 0."))
                                    .put("color", str("Hex color (default #8B5CF6)."))
                                    .put("flipbook", bool("Enable 4x4 flipbook settings.")),
                            "name")));

            // 2. VisualLoop (real native OpenGL ES / 2D viewport + PNG screenshot inspection)
            list.add(new ToolSpec("viewport_render", "VisualLoop Render", "visual_loop", "OceanViewportActivity", "1.0",
                    "Open and render a 2D PNG/JPG/WebP texture or 3D OBJ/GLB mesh (by Library asset id or path) in Ocean's live native Viewport.",
                    true, true, "Native GLES Viewport", 30,
                    schema(new JSONObject()
                                    .put("path", str("Library asset ID or absolute file path."))
                                    .put("mode", str("Optional: auto, 2d, 3d, flipbook.")),
                            "path")));

            list.add(new ToolSpec("viewport_control", "VisualLoop Control", "visual_loop", "OceanViewportActivity", "1.0",
                    "Control active Ocean Viewport camera/mode (status, reset, wireframe, solid, rotate, zoom, flipbook).",
                    true, true, "Native GLES Viewport", 15,
                    schema(new JSONObject()
                                    .put("action", str("One of: status, reset, wireframe, solid, rotate, zoom, flipbook."))
                                    .put("yaw", num("Rotation yaw degrees."))
                                    .put("pitch", num("Rotation pitch degrees."))
                                    .put("zoom", num("Zoom factor.")),
                            "action")));

            list.add(new ToolSpec("viewport_screenshot", "VisualLoop Screenshot", "visual_loop", "OceanViewportActivity", "1.0",
                    "Capture actual PNG screenshot from the active Ocean Viewport for visual inspection (never fabricates previews).",
                    false, true, "Returns image_base64 when Viewport is open", 15,
                    schema(new JSONObject())));

            // 3. Persistent Asset Library (versioned, non-destructive, project-scoped)
            list.add(new ToolSpec("library_search", "Search Asset Library", "asset_library", "OceanLibraryStore", "1.0",
                    "Search existing Ocean Asset Library items first before generating new assets; syncs Terminal outputs automatically.",
                    false, true, "~/library/index.json", 20,
                    schema(new JSONObject()
                            .put("query", str("Optional search query matching name, category, or tags."))
                            .put("category", str("Optional category filter: all, 2d-texture, 3d-mesh, vfx-script, audio.")))));

            list.add(new ToolSpec("library_get", "Get Library Asset Metadata", "asset_library", "OceanLibraryStore", "1.0",
                    "Fetch full metadata, version, dependencies, and optional PNG preview for a saved Asset Library item.",
                    false, true, "~/library/index.json", 15,
                    schema(new JSONObject()
                                    .put("id", str("Asset ID from library_search."))
                                    .put("include_image", bool("Include base64 PNG image if asset is PNG.")),
                            "id")));

            list.add(new ToolSpec("library_save_versioned", "Save Versioned Asset", "asset_library", "OceanLibraryStore", "1.0",
                    "Save a Terminal workspace file into the persistent Library as a new non-destructive version linked to the active project.",
                    true, true, "Immutable SHA-256 versioning", 25,
                    schema(new JSONObject()
                                    .put("path", str("Workspace file path inside Ocean home."))
                                    .put("name", str("Logical asset display name."))
                                    .put("category", str("Optional category override."))
                                    .put("parent_asset_id", str("Optional previous version asset ID."))
                                    .put("approved", bool("Mark version as user-approved (default false).")),
                            "path", "name")));

            list.add(new ToolSpec("library_send_to_rostudio", "Send Asset to RoStudio", "asset_library", "RoStudioBridge", "1.0",
                    "Stage a saved Library asset into RoStudio's Imports folder and launch RoStudio for .rbxl/.rbxm or report staged path honestly.",
                    true, true, "Stages into files/imports/", 25,
                    schema(new JSONObject()
                                    .put("asset_id", str("Asset ID from library_search."))
                                    .put("open_in_rostudio", bool("Launch RoStudio if file is .rbxl/.rbxm (default true).")),
                            "asset_id")));

            // 4. Native Terminal Structured Package Adapters (~6,693 packages)
            list.add(new ToolSpec("terminal_pkg_search", "Search Ocean Packages", "terminal_pkg", "OceanPackageCatalog", "1.0",
                    "Search Ocean's native APT package repository (~6,693 packages) cleanly without arbitrary shell access.",
                    false, aptReady, aptReady ? "apt-cache available" : "Bootstrap terminal first", 30,
                    schema(new JSONObject().put("query", str("Search keyword (e.g. blender, ffmpeg, luau, imagemagick).")), "query")));

            list.add(new ToolSpec("terminal_pkg_info", "Inspect Ocean Package", "terminal_pkg", "OceanPackageCatalog", "1.0",
                    "Show package version, depends, installed size, and description from Ocean's APT catalog.",
                    false, aptReady, aptReady ? "apt-cache available" : "Bootstrap terminal first", 20,
                    schema(new JSONObject().put("package_name", str("Exact APT package name.")), "package_name")));

            list.add(new ToolSpec("terminal_pkg_install", "Install Ocean Package", "terminal_pkg", "OceanPackageCatalog", "1.0",
                    "Install one authorized package from Ocean's APT repository (strict package-name validation; requires permission).",
                    true, aptReady, aptReady ? "Permission-gated" : "Bootstrap terminal first", 300,
                    schema(new JSONObject().put("package_name", str("Exact package name to install.")), "package_name")));

            // 5. Roblox Integration & ProviderHub Status (strictly separates auth scopes & capabilities)
            list.add(new ToolSpec("roblox_status", "Roblox Capability Status", "roblox", "ProviderHub", "1.0",
                    "Report truthful Roblox status separating account auth, Open Cloud API key, RoStudio local engine, and unsupported desktop-only Studio features.",
                    false, true, "Read-only capability matrix", 10,
                    schema(new JSONObject())));

            // 6. Ocean Memory (per-project persistent context)
            list.add(new ToolSpec("memory_summary", "Project Memory Summary", "ocean_memory", "OceanMemoryStore", "1.0",
                    "Read active project boundary, approved decisions, asset reference counts, recent task graphs, and VisualLoop iteration counts.",
                    false, true, "ocean_memory/", 10,
                    schema(new JSONObject())));

            list.add(new ToolSpec("memory_record_decision", "Record Project Decision", "ocean_memory", "OceanMemoryStore", "1.0",
                    "Persist an approved architectural, VFX, or design decision into the active Ocean project's memory.",
                    true, true, "ocean_memory/", 10,
                    schema(new JSONObject()
                                    .put("topic", str("Short topic key."))
                                    .put("decision", str("Decision content to persist.")),
                            "topic", "decision")));

            // 7. Existing connected provider / RoStudio / Library tools (reused from OceanConnectedToolBridge)
            list.add(new ToolSpec("list_connected_tools", "List Connected Tools", "provider_api", "OceanConnectedToolBridge", "1.0",
                    "List every connected provider, auth mode, active model, and callable tool name.",
                    false, true, "ProviderConnectionStore", 10, schema(new JSONObject())));

            list.add(new ToolSpec("call_provider_tool", "Call Provider Tool", "provider_api", "OceanConnectedToolBridge", "1.0",
                    "Execute a connected provider API tool using Keystore-sealed credentials (including Roblox X-CSRF-TOKEN retry).",
                    true, true, "Keystore-sealed auth", 30,
                    schema(new JSONObject()
                                    .put("provider_id", str("Connected provider ID."))
                                    .put("tool_name", str("Exact tool name from list_connected_tools."))
                                    .put("params_json", str("Optional JSON path params string."))
                                    .put("body_json", str("Optional JSON body string.")),
                            "provider_id", "tool_name")));

            list.add(new ToolSpec("open_rostudio", "Open RoStudio", "rostudio", "RoStudioBridge", "1.0",
                    "Launch Ocean's embedded RoStudio mobile Roblox development engine (:rostudio process) with MCP & synced AI config.",
                    true, true, "Embedded rustudio v0.11.5 (GPL-3.0)", 15,
                    schema(new JSONObject().put("file_path", str("Optional absolute .rbxl/.rbxlx/.rbxm/.rbxmx path.")))));

            list.add(new ToolSpec("rostudio_mcp", "RoStudio MCP Call", "rostudio", "RoStudioBridge", "1.0",
                    "Call RoStudio's live built-in MCP server (127.0.0.1:44755): status, list_tools, call_tool. Reports unreachable honestly if RoStudio is closed.",
                    true, true, rostudioReachable ? "Online" : "Checked live on call", 30,
                    schema(new JSONObject()
                                    .put("action", str("status, list_tools, or call_tool."))
                                    .put("tool_name", str("Tool name when action=call_tool."))
                                    .put("arguments_json", str("Optional JSON args string for call_tool.")),
                            "action")));

            // 8. Dynamically register connected external MCP server tools (zero duplication)
            for (McpServerConfig server : mcpClient.listServers()) {
                if (!server.isConnected() || server.tools == null) continue;
                for (int i = 0; i < server.tools.length(); i++) {
                    JSONObject t = server.tools.optJSONObject(i);
                    if (t == null) continue;
                    String rawName = t.optString("name", "").trim();
                    if (rawName.isEmpty() || (server.disabledTools != null && server.disabledTools.contains(rawName))) continue;
                    JSONObject s = t.optJSONObject("inputSchema");
                    JSONObject props = s != null ? s.optJSONObject("properties") : null;
                    JSONArray req = s != null ? s.optJSONArray("required") : null;
                    list.add(new ToolSpec(rawName, rawName, "mcp_external", "MCP:" + server.name,
                            server.serverVersion == null ? "1.0" : server.serverVersion,
                            t.optString("description", rawName), true, true, "Connected MCP server", 45,
                            new JSONObject()
                                    .put("type", "object")
                                    .put("properties", props == null ? new JSONObject() : new JSONObject(props.toString()))
                                    .put("required", req == null ? new JSONArray() : new JSONArray(req.toString()))));
                }
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public static boolean handles(@NonNull String toolId, @NonNull McpClientManager mcpClient) {
        if (OceanConnectedToolBridge.handles(toolId)) return true;
        switch (toolId) {
            case "flare_bake_texture":
            case "flare_bake_mesh":
            case "flare_alpha":
            case "flare_luau":
            case "viewport_render":
            case "viewport_control":
            case "viewport_screenshot":
            case "library_search":
            case "library_get":
            case "library_save_versioned":
            case "library_send_to_rostudio":
            case "terminal_pkg_search":
            case "terminal_pkg_info":
            case "terminal_pkg_install":
            case "roblox_status":
            case "memory_summary":
            case "memory_record_decision":
                return true;
            default:
                return mcpClient.isMcpTool(toolId);
        }
    }

    public static boolean isMutatingTool(@NonNull String toolId) {
        switch (toolId) {
            case "viewport_screenshot":
            case "library_search":
            case "library_get":
            case "library_assets":
            case "list_library_assets":
            case "terminal_pkg_search":
            case "terminal_pkg_info":
            case "roblox_status":
            case "memory_summary":
            case "list_connected_tools":
            case "list_runtime_ports":
            case "list_ocean_plugins":
            case "device_status":
            case "list_android_apps":
            case "inspect_android_screen":
            case "capture_android_screen":
                return false;
            default:
                return true;
        }
    }

    @NonNull
    public static JSONArray buildDeclarationsForAgent(@NonNull Context ctx, @NonNull McpClientManager mcpClient, @Nullable AgentProfile agent) {
        JSONArray out = new JSONArray();
        for (ToolSpec spec : catalog(ctx, mcpClient)) {
            if (!isPermitted(ctx, agent, spec.id, spec.mutating)) continue;
            try {
                out.put(spec.toDeclaration());
            } catch (Throwable ignored) {}
        }
        return out;
    }

    @NonNull
    public static JSONObject execute(@NonNull Context ctx, @Nullable AgentProfile agent,
                                     @NonNull McpClientManager mcpClient,
                                     @NonNull String toolId, @NonNull JSONObject args) {
        long start = System.currentTimeMillis();
        String agentId = agent == null ? "lead" : agent.id;
        boolean mutating = isMutatingTool(toolId);
        OceanMemoryStore mem = OceanMemoryStore.getInstance(ctx);
        String projectId = mem.getActiveProjectId();

        if (!isPermitted(ctx, agent, toolId, mutating)) {
            String reason = !isGloballyAllowed(ctx, toolId)
                    ? "Global permission disabled for tool '" + toolId + "' in ToolMesh."
                    : "Agent '" + agentId + "' lacks permission for tool '" + toolId + "' (check Agent Control Center permissions/role).";
            mem.recordToolExecution(projectId, agentId, toolId, false, true, 0, reason);
            try {
                return new JSONObject().put("ok", false).put("denied", true).put("error", reason).put("exit_code", 403);
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }

        try {
            JSONObject res = dispatchReal(ctx, mcpClient, toolId, args, projectId);
            boolean ok = res.optInt("exit_code", 0) == 0 && res.optBoolean("ok", true);
            int dur = (int) (System.currentTimeMillis() - start);
            mem.recordToolExecution(projectId, agentId, toolId, ok, false, dur,
                    ok ? "ok" : res.optString("error", "exit=" + res.optInt("exit_code", -1)));
            return res;
        } catch (Throwable t) {
            int dur = (int) (System.currentTimeMillis() - start);
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            mem.recordToolExecution(projectId, agentId, toolId, false, false, dur, msg);
            try {
                return new JSONObject().put("ok", false).put("error", msg).put("exit_code", -1);
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
    }

    private static JSONObject dispatchReal(Context ctx, McpClientManager mcpClient, String toolId,
                                           JSONObject args, String projectId) throws Exception {
        OceanPaths paths = new OceanPaths(ctx);
        OceanLibraryStore lib = new OceanLibraryStore(ctx);
        OceanMemoryStore mem = OceanMemoryStore.getInstance(ctx);

        if (OceanConnectedToolBridge.handles(toolId)) {
            return OceanConnectedToolBridge.execute(ctx, toolId, args);
        }

        switch (toolId) {
            case "flare_bake_texture": {
                String type = args.getString("type");
                File out = new File(lib.root(), "flare_" + safeFile(type) + "_" + System.currentTimeMillis() + ".png");
                JSONObject res = OceanFlareRunner.run(ctx, "texture", "--type", type,
                        "--size", String.valueOf(args.optInt("size", 512)),
                        "--color", args.optString("color", "#8B5CF6"),
                        "--core", args.optString("core", "#FFFFFF"),
                        "--seed", String.valueOf(args.optInt("seed", 1)),
                        "--out", out.getAbsolutePath());
                if (args.optBoolean("save_to_library", true) && out.isFile()) {
                    JSONObject saved = lib.saveVersioned(ctx, out, args.optString("name", out.getName()), "2d-texture",
                            new JSONArray().put("flare").put(type), projectId, "", new JSONArray(), false);
                    res.put("libraryAsset", saved);
                }
                if (out.isFile() && out.length() < 1500000) {
                    res.put("image_base64", Base64.encodeToString(readAll(out), Base64.NO_WRAP));
                    res.put("media_type", "image/png");
                }
                return res.put("ok", true).put("exit_code", 0);
            }
            case "flare_bake_mesh": {
                String shape = args.getString("shape");
                String fmt = "obj".equalsIgnoreCase(args.optString("format", "glb")) ? "obj" : "glb";
                File out = new File(lib.root(), "flare_" + safeFile(shape) + "_" + System.currentTimeMillis() + "." + fmt);
                JSONObject res = OceanFlareRunner.run(ctx, "mesh", "--shape", shape,
                        "--format", fmt,
                        "--twist", String.valueOf(args.optDouble("twist", 45)),
                        "--segments", String.valueOf(args.optInt("segments", 48)),
                        "--color", args.optString("color", "#8B5CF6"),
                        "--out", out.getAbsolutePath());
                if (out.isFile()) {
                    res.put("libraryAsset", lib.saveVersioned(ctx, out, args.optString("name", out.getName()), "3d-mesh",
                            new JSONArray().put("flare").put(shape).put(fmt), projectId, "", new JSONArray(), false));
                }
                return res.put("ok", true).put("exit_code", 0);
            }
            case "flare_alpha": {
                File inFile = resolveWorkspaceFile(paths, args.getString("input"));
                File outFile = resolveWorkspaceFile(paths, args.getString("output"));
                return OceanFlareRunner.run(ctx, "alpha",
                        "--in", inFile.getAbsolutePath(),
                        "--out", outFile.getAbsolutePath(),
                        "--threshold", String.valueOf(args.optDouble("threshold", 0.04)),
                        "--boost", String.valueOf(args.optDouble("boost", 1.25))).put("ok", true).put("exit_code", 0);
            }
            case "flare_luau": {
                String nm = args.getString("name");
                File out = new File(lib.root(), safeFile(nm) + ".luau");
                List<String> cli = new ArrayList<>();
                cli.add("luau"); cli.add("--name"); cli.add(nm);
                cli.add("--texture-id"); cli.add(args.optString("texture_id", "rbxassetid://0"));
                cli.add("--mesh-id"); cli.add(args.optString("mesh_id", "rbxassetid://0"));
                cli.add("--color"); cli.add(args.optString("color", "#8B5CF6"));
                if (args.optBoolean("flipbook", false)) cli.add("--flipbook");
                cli.add("--out"); cli.add(out.getAbsolutePath());
                JSONObject res = OceanFlareRunner.run(ctx, cli.toArray(new String[0]));
                if (out.isFile()) {
                    res.put("libraryAsset", lib.saveVersioned(ctx, out, out.getName(), "vfx-script",
                            new JSONArray().put("flare").put("luau"), projectId, "", new JSONArray(), false));
                }
                return res.put("ok", true).put("exit_code", 0);
            }
            case "viewport_render": {
                String target = args.getString("path");
                JSONObject found = lib.get(target);
                if (found != null) target = found.optString("path");
                else target = resolveWorkspaceFile(paths, target).getAbsolutePath();
                JSONObject payload = new JSONObject(args.toString()).put("path", target);
                JSONObject res = OceanViewportActivity.control(ctx, "render", payload);
                return res.put("exit_code", res.optBoolean("ok", false) ? 0 : -1);
            }
            case "viewport_control": {
                JSONObject res = OceanViewportActivity.control(ctx, args.getString("action"), args);
                return res.put("exit_code", res.optBoolean("ok", false) ? 0 : -1);
            }
            case "viewport_screenshot": {
                JSONObject res = OceanViewportActivity.captureScreenshot();
                boolean ok = res.optBoolean("ok", false);
                if (ok && res.has("pngBase64")) {
                    res.put("image_base64", res.getString("pngBase64"));
                    res.put("media_type", "image/png");
                    mem.recordIteration(projectId, args.optString("asset_id", "viewport"),
                            "visual_inspection", "Viewport screenshot captured (" + res.optInt("width") + "x" + res.optInt("height") + ")", true);
                }
                return res.put("exit_code", ok ? 0 : -1);
            }
            case "library_search": {
                lib.scanAndSyncWorkspace(ctx);
                List<JSONObject> hits = lib.search(args.optString("query", ""), args.optString("category", "all"));
                JSONArray arr = new JSONArray();
                for (int i = 0; i < hits.size() && i < 60; i++) arr.put(hits.get(i));
                return new JSONObject().put("ok", true).put("count", hits.size()).put("items", arr).put("exit_code", 0);
            }
            case "library_get": {
                JSONObject item = lib.get(args.getString("id"));
                if (item == null) return new JSONObject().put("ok", false).put("error", "Asset not found").put("exit_code", 404);
                JSONObject out = new JSONObject(item.toString()).put("ok", true).put("exit_code", 0);
                if (args.optBoolean("include_image", false)) {
                    File f = new File(item.optString("path"));
                    if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".png") && f.length() < 1500000) {
                        out.put("image_base64", Base64.encodeToString(readAll(f), Base64.NO_WRAP));
                        out.put("media_type", "image/png");
                    }
                }
                return out;
            }
            case "library_save_versioned": {
                File src = resolveWorkspaceFile(paths, args.getString("path"));
                JSONObject saved = lib.saveVersioned(ctx, src, args.getString("name"),
                        args.optString("category", ""), new JSONArray().put("agent"),
                        projectId, args.optString("parent_asset_id", ""),
                        new JSONArray(), args.optBoolean("approved", false));
                return new JSONObject().put("ok", true).put("asset", saved).put("exit_code", 0);
            }
            case "library_send_to_rostudio": {
                JSONObject item = lib.get(args.getString("asset_id"));
                if (item == null) return new JSONObject().put("ok", false).put("error", "Asset not found in Library").put("exit_code", 404);
                File src = new File(item.optString("path"));
                if (!src.isFile()) return new JSONObject().put("ok", false).put("error", "Asset file missing on disk").put("exit_code", 404);
                File imports = new File(ctx.getFilesDir(), "imports");
                if (!imports.exists()) imports.mkdirs();
                File dst = new File(imports, src.getName());
                copyFile(src, dst);
                mem.recordFileRef(projectId, dst.getAbsolutePath(), "rostudio_import");
                String lower = dst.getName().toLowerCase(Locale.ROOT);
                boolean isPlaceOrModel = lower.endsWith(".rbxl") || lower.endsWith(".rbxlx") || lower.endsWith(".rbxm") || lower.endsWith(".rbxmx");
                if (args.optBoolean("open_in_rostudio", true)) {
                    RoStudioBridge.launch(ctx, isPlaceOrModel ? dst.getAbsolutePath() : null);
                }
                OceanEventBus.get().emit(OceanEventBus.Topic.ROSTUDIO_CHANGED, dst.getAbsolutePath());
                return new JSONObject().put("ok", true).put("stagedPath", dst.getAbsolutePath())
                        .put("openedDirect", isPlaceOrModel)
                        .put("note", isPlaceOrModel ? "Opened directly in RoStudio" : "Staged in RoStudio Imports folder for asset import")
                        .put("exit_code", 0);
            }
            case "terminal_pkg_search": {
                String q = args.getString("query").trim();
                if (q.isEmpty() || q.length() > 64) throw new IllegalArgumentException("Invalid package search query");
                return execApt(paths, "apt-cache", "search", "--", q);
            }
            case "terminal_pkg_info": {
                String pkg = validatePkgName(args.getString("package_name"));
                return execApt(paths, "apt-cache", "show", pkg);
            }
            case "terminal_pkg_install": {
                String pkg = validatePkgName(args.getString("package_name"));
                return execApt(paths, "pkg", "install", "-y", pkg);
            }
            case "roblox_status": {
                ProviderConnection rbx = new ProviderConnectionStore(ctx).findByProviderId("roblox");
                boolean connected = rbx != null && rbx.status == ConnectionStatus.CONNECTED;
                boolean isCookie = connected && rbx.scopes != null && rbx.scopes.contains("session:cookie");
                boolean hasOpenCloudKey = connected && !isCookie;
                return new JSONObject()
                        .put("ok", true)
                        .put("connected", connected)
                        .put("account", connected && rbx.displayAccount != null ? rbx.displayAccount : "")
                        .put("auth_mode", !connected ? "none" : (isCookie ? "account_session_cookie" : "open_cloud_api_key"))
                        .put("open_cloud_enabled", hasOpenCloudKey)
                        .put("rostudio_local_engine", "available (embedded rustudio v0.11.5 GPL-3.0)")
                        .put("rostudio_mcp_reachable", RoStudioBridge.isMcpReachable(ctx))
                        .put("official_desktop_studio_required", false)
                        .put("desktop_worker_paired", false)
                        .put("supported_note", "Account auth does NOT grant Open Cloud permissions automatically; use Open Cloud API key for Cloud publishing endpoints.")
                        .put("exit_code", 0);
            }
            case "memory_summary": {
                return mem.summary(projectId).put("ok", true).put("exit_code", 0);
            }
            case "memory_record_decision": {
                mem.recordDecision(projectId, args.getString("topic"), args.getString("decision"), "agent");
                return new JSONObject().put("ok", true).put("projectId", projectId).put("exit_code", 0);
            }
            default: {
                if (mcpClient.isMcpTool(toolId)) {
                    String out = mcpClient.callTool(toolId, args);
                    try {
                        return new JSONObject(out).put("exit_code", 0);
                    } catch (Throwable ignored) {
                        return new JSONObject().put("ok", true).put("output", out).put("exit_code", 0);
                    }
                }
                throw new IllegalArgumentException("Unknown ToolMesh tool: " + toolId);
            }
        }
    }

    private static JSONObject execApt(OceanPaths paths, String binName, String... args) throws Exception {
        File bin = new File(paths.prefix(), "bin/" + binName);
        if (!bin.isFile()) {
            throw new IOException("Terminal tool '" + binName + "' not installed in Ocean prefix.");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        for (String a : args) cmd.add(a);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("PREFIX", paths.prefix().getAbsolutePath());
        pb.environment().put("HOME", paths.home().getAbsolutePath());
        pb.environment().put("PATH", paths.prefix().getAbsolutePath() + "/bin:/system/bin");
        pb.environment().put("TMPDIR", paths.temp().getAbsolutePath());
        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread t1 = new Thread(() -> pipeCap(proc.getInputStream(), outBuf, 65536));
        Thread t2 = new Thread(() -> pipeCap(proc.getErrorStream(), errBuf, 32768));
        t1.start(); t2.start();
        boolean done = proc.waitFor(binName.equals("pkg") ? 300 : 30, TimeUnit.SECONDS);
        if (!done) proc.destroyForcibly();
        t1.join(1000); t2.join(1000);
        int code = done ? proc.exitValue() : 124;
        return new JSONObject()
                .put("ok", code == 0)
                .put("exit_code", code)
                .put("stdout", outBuf.toString("UTF-8"))
                .put("stderr", errBuf.toString("UTF-8"));
    }

    private static String validatePkgName(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_PKG_NAME.matcher(s).matches()) {
            throw new IllegalArgumentException("Invalid package name (must match [a-z0-9][a-z0-9+.-]{0,63}).");
        }
        return s;
    }

    private static File resolveWorkspaceFile(OceanPaths paths, String raw) throws IOException {
        File home = paths.home().getCanonicalFile();
        File candidate = new File(raw);
        if (!candidate.isAbsolute()) candidate = new File(home, raw);
        File canon = candidate.getCanonicalFile();
        if (!canon.getPath().startsWith(home.getPath())) {
            throw new IOException("Access denied outside Ocean workspace home.");
        }
        return canon;
    }

    private static String safeFile(String s) {
        String c = s == null ? "asset" : s.replaceAll("[^A-Za-z0-9_-]+", "_");
        return c.length() > 40 ? c.substring(0, 40) : (c.isEmpty() ? "asset" : c);
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = fis.read(b)) >= 0) buf.write(b, 0, n);
            return buf.toByteArray();
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src); java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) >= 0) out.write(b, 0, n);
        }
    }

    private static void pipeCap(InputStream in, ByteArrayOutputStream out, int max) {
        try {
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) >= 0 && out.size() < max) out.write(b, 0, Math.min(n, max - out.size()));
        } catch (Throwable ignored) {}
    }

    private static JSONObject str(String d) throws Exception { return new JSONObject().put("type", "string").put("description", d); }
    private static JSONObject integer(String d) throws Exception { return new JSONObject().put("type", "integer").put("description", d); }
    private static JSONObject num(String d) throws Exception { return new JSONObject().put("type", "number").put("description", d); }
    private static JSONObject bool(String d) throws Exception { return new JSONObject().put("type", "boolean").put("description", d); }
    private static JSONObject schema(JSONObject props, String... req) throws Exception {
        JSONObject s = new JSONObject().put("type", "object").put("properties", props);
        if (req != null && req.length > 0) {
            JSONArray r = new JSONArray();
            for (String k : req) r.put(k);
            s.put("required", r);
        }
        return s;
    }
}
