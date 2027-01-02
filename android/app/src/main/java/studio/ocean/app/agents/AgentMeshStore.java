package studio.ocean.app.agents;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.core.OceanEventBus;

/**
 * Persistent configuration store for Ocean's user-controlled multi-agent system (AgentMesh).
 * Every toggle here directly governs AgentMeshOrchestrator execution and OceanToolMesh permissions.
 */
public final class AgentMeshStore {
    public static final String MODE_SINGLE = "single";
    public static final String MODE_MULTI = "multi";
    public static final String ASSIGN_AUTO = "auto";
    public static final String ASSIGN_MANUAL = "manual";

    public static final class Settings {
        public boolean subAgentsEnabled = false;       // Explicit user opt-in; never force sub-agents
        public String executionMode = MODE_SINGLE;     // single | multi
        public String assignmentMode = ASSIGN_AUTO;    // auto | manual
        public int maxActiveSubAgents = 3;             // 1..6
        public int maxConcurrentAgents = 2;            // 1..4
        public int maxDelegationDepth = 1;             // 0..3
        public boolean allowFurtherDelegation = false;
        public boolean allowRouteFallback = false;     // Never silently swap Lead Agent unless enabled
        public int taskBudgetMaxToolCalls = 24;          // 1..64
        public String leadAgentId = "lead";
        public List<String> leadAgentIds = new ArrayList<>(java.util.Collections.singletonList("lead"));

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                if (leadAgentIds == null || leadAgentIds.isEmpty()) {
                    leadAgentIds = new ArrayList<>(java.util.Collections.singletonList(leadAgentId == null ? "lead" : leadAgentId));
                }
                o.put("subAgentsEnabled", subAgentsEnabled)
                        .put("executionMode", executionMode)
                        .put("assignmentMode", assignmentMode)
                        .put("maxActiveSubAgents", maxActiveSubAgents)
                        .put("maxConcurrentAgents", maxConcurrentAgents)
                        .put("maxDelegationDepth", maxDelegationDepth)
                        .put("allowFurtherDelegation", allowFurtherDelegation)
                        .put("allowRouteFallback", allowRouteFallback)
                        .put("taskBudgetMaxToolCalls", taskBudgetMaxToolCalls)
                        .put("leadAgentId", leadAgentId)
                        .put("leadAgentIds", new JSONArray(leadAgentIds));
            } catch (Throwable ignored) {}
            return o;
        }

        public static Settings fromJson(JSONObject o) {
            Settings s = new Settings();
            if (o == null) return s;
            s.subAgentsEnabled = o.optBoolean("subAgentsEnabled", false);
            s.executionMode = MODE_MULTI.equals(o.optString("executionMode")) ? MODE_MULTI : MODE_SINGLE;
            s.assignmentMode = ASSIGN_MANUAL.equals(o.optString("assignmentMode")) ? ASSIGN_MANUAL : ASSIGN_AUTO;
            s.maxActiveSubAgents = clamp(o.optInt("maxActiveSubAgents", 3), 1, 6);
            s.maxConcurrentAgents = clamp(o.optInt("maxConcurrentAgents", 2), 1, 4);
            s.maxDelegationDepth = clamp(o.optInt("maxDelegationDepth", 1), 0, 3);
            s.allowFurtherDelegation = o.optBoolean("allowFurtherDelegation", false);
            s.allowRouteFallback = o.optBoolean("allowRouteFallback", false);
            s.taskBudgetMaxToolCalls = clamp(o.optInt("taskBudgetMaxToolCalls", 24), 1, 64);
            s.leadAgentId = o.optString("leadAgentId", "lead");
            s.leadAgentIds = new ArrayList<>();
            JSONArray la = o.optJSONArray("leadAgentIds");
            if (la != null) {
                for (int i = 0; i < la.length() && s.leadAgentIds.size() < 3; i++) {
                    String id = la.optString(i, "").trim();
                    if (!id.isEmpty() && !s.leadAgentIds.contains(id)) s.leadAgentIds.add(id);
                }
            }
            if (s.leadAgentIds.isEmpty()) s.leadAgentIds.add(s.leadAgentId.isEmpty() ? "lead" : s.leadAgentId);
            s.leadAgentId = s.leadAgentIds.get(0);
            return s;
        }
    }

    private static final Object LOCK = new Object();
    private static volatile AgentMeshStore instance;

    public static synchronized AgentMeshStore getInstance(@NonNull Context ctx) {
        if (instance == null) {
            instance = new AgentMeshStore(ctx.getApplicationContext());
        }
        return instance;
    }

    private final File file;
    private Settings settings = new Settings();
    private final List<AgentProfile> agents = new ArrayList<>();

    public AgentMeshStore(@NonNull Context ctx) {
        this(new File(ctx.getApplicationContext().getFilesDir(), "ocean_agent_mesh.json"));
    }

    /** Explicit file constructor for JVM unit tests. */
    public AgentMeshStore(@NonNull File storageFile) {
        this.file = storageFile;
        load();
    }

    public Settings getSettings() {
        synchronized (LOCK) {
            return Settings.fromJson(settings.toJson());
        }
    }

    public void saveSettings(@NonNull Settings next) {
        boolean leadChanged;
        synchronized (LOCK) {
            leadChanged = !next.leadAgentId.equals(this.settings.leadAgentId);
            this.settings = Settings.fromJson(next.toJson());
            persistLocked();
        }
        OceanEventBus.get().emit(OceanEventBus.Topic.AGENTS_CHANGED, "settings");
        if (leadChanged) {
            OceanEventBus.get().emit(OceanEventBus.Topic.LEAD_CHANGED, next.leadAgentId);
        }
    }

    public List<AgentProfile> listAgents() {
        synchronized (LOCK) {
            List<AgentProfile> out = new ArrayList<>();
            for (AgentProfile p : agents) out.add(AgentProfile.fromJson(p.toJson()));
            return out;
        }
    }

    @Nullable
    public AgentProfile findAgent(@Nullable String id) {
        if (id == null) return null;
        synchronized (LOCK) {
            for (AgentProfile p : agents) {
                if (id.equals(p.id)) return AgentProfile.fromJson(p.toJson());
            }
            return null;
        }
    }

    @NonNull
    public AgentProfile getLeadAgent() {
        synchronized (LOCK) {
            for (AgentProfile p : agents) {
                if (settings.leadAgentId.equals(p.id)) return AgentProfile.fromJson(p.toJson());
            }
            if (!agents.isEmpty()) return AgentProfile.fromJson(agents.get(0).toJson());
            AgentProfile fallback = defaultProfiles().get(0);
            agents.add(fallback);
            persistLocked();
            return AgentProfile.fromJson(fallback.toJson());
        }
    }

    public void upsertAgent(@NonNull AgentProfile profile) {
        synchronized (LOCK) {
            int idx = -1;
            for (int i = 0; i < agents.size(); i++) {
                if (agents.get(i).id.equals(profile.id)) { idx = i; break; }
            }
            AgentProfile copy = AgentProfile.fromJson(profile.toJson());
            if (idx >= 0) agents.set(idx, copy);
            else agents.add(copy);
            persistLocked();
        }
        OceanEventBus.get().emit(OceanEventBus.Topic.AGENTS_CHANGED, profile.id);
    }

    public AgentProfile createCustomAgent(@NonNull String name, @NonNull String role, @NonNull String instructions) {
        String id = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        AgentProfile p = new AgentProfile(id, name.trim(), role.trim(), "Custom agent created by user.");
        p.instructions = instructions.trim();
        p.enabled = true;
        p.permissionLevel = AgentProfile.PERM_WORKSPACE;
        upsertAgent(p);
        return p;
    }

    public boolean deleteAgent(@NonNull String id) {
        if ("lead".equals(id)) return false;
        boolean removed = false;
        synchronized (LOCK) {
            for (int i = 0; i < agents.size(); i++) {
                if (agents.get(i).id.equals(id)) {
                    agents.remove(i);
                    removed = true;
                    break;
                }
            }
            if (removed) {
                if (id.equals(settings.leadAgentId)) settings.leadAgentId = "lead";
                persistLocked();
            }
        }
        if (removed) OceanEventBus.get().emit(OceanEventBus.Topic.AGENTS_CHANGED, id);
        return removed;
    }

    public void setToolPermission(@NonNull String agentId, @NonNull String toolId, boolean allowed) {
        synchronized (LOCK) {
            for (AgentProfile p : agents) {
                if (!p.id.equals(agentId)) continue;
                if (allowed) {
                    p.deniedTools.remove(toolId);
                    if (!p.allowedTools.isEmpty() && !p.allowedTools.contains(toolId)) p.allowedTools.add(toolId);
                } else {
                    if (!p.deniedTools.contains(toolId)) p.deniedTools.add(toolId);
                    p.allowedTools.remove(toolId);
                }
                persistLocked();
                break;
            }
        }
        OceanEventBus.get().emit(OceanEventBus.Topic.TOOLS_CHANGED, agentId + ":" + toolId);
    }

    public void updateRuntimeState(@NonNull String agentId, @NonNull String status, @NonNull String currentTask, @Nullable String lastOutput) {
        synchronized (LOCK) {
            for (AgentProfile p : agents) {
                if (!p.id.equals(agentId)) continue;
                p.status = status;
                p.currentTask = currentTask;
                if (lastOutput != null) {
                    p.lastOutput = lastOutput.length() > 1000 ? lastOutput.substring(0, 1000) : lastOutput;
                }
                p.lastActivityMs = System.currentTimeMillis();
                persistLocked();
                break;
            }
        }
        OceanEventBus.get().emit(OceanEventBus.Topic.TASK_UPDATED, agentId);
    }

    private void load() {
        synchronized (LOCK) {
            agents.clear();
            if (file.isFile()) {
                try (FileInputStream fis = new FileInputStream(file)) {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] b = new byte[4096]; int n;
                    while ((n = fis.read(b)) >= 0) buf.write(b, 0, n);
                    JSONObject root = new JSONObject(buf.toString("UTF-8"));
                    settings = Settings.fromJson(root.optJSONObject("settings"));
                    JSONArray arr = root.optJSONArray("agents");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o != null) agents.add(AgentProfile.fromJson(o));
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (agents.isEmpty()) {
                agents.addAll(defaultProfiles());
                persistLocked();
            }
        }
    }

    private void persistLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (AgentProfile p : agents) arr.put(p.toJson());
            JSONObject root = new JSONObject()
                    .put("settings", settings.toJson())
                    .put("agents", arr);
            if (file.getParentFile() != null) file.getParentFile().mkdirs();
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                fos.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    fos.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                tmp.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static List<AgentProfile> defaultProfiles() {
        List<AgentProfile> list = new ArrayList<>();

        AgentProfile lead = new AgentProfile("lead", "Lead Agent", "Coordinator",
                "Plans tasks, delegates to enabled specialists when allowed, merges and validates results.");
        lead.allowDelegation = true;
        lead.maxDelegationDepth = 2;
        lead.permissionLevel = AgentProfile.PERM_FULL;
        lead.instructions = "Break complex requests into clear steps. Respect user agent settings strictly. Verify outputs before reporting completion.";
        list.add(lead);

        AgentProfile d3 = new AgentProfile("3d-specialist", "3D Specialist", "3D Modeling & Meshes",
                "Creates and refines meshes, materials, textures, and verifies geometry in Viewport.");
        d3.permissionLevel = AgentProfile.PERM_WORKSPACE;
        d3.instructions = "Search Ocean Asset Library first. Bake procedural meshes/textures via Ocean-Flare or authorized terminal tools. Save versioned outputs and inspect with VisualLoop.";
        d3.deniedTools.add("terminal_pkg_install");
        list.add(d3);

        AgentProfile vfx = new AgentProfile("vfx-specialist", "VFX Specialist", "Roblox VFX & Ocean-Flare",
                "Builds layered Roblox VFX (textures, flipbooks, curved meshes, Luau scripts) and inspects previews.");
        vfx.permissionLevel = AgentProfile.PERM_WORKSPACE;
        vfx.instructions = "Use layered geometry, textures, flipbooks, curves, lighting, and depth rather than flat blocks. Always render and inspect previews via VisualLoop before concluding.";
        vfx.deniedTools.add("terminal_pkg_install");
        list.add(vfx);

        AgentProfile rbx = new AgentProfile("roblox-dev", "Roblox Developer", "Roblox & RoStudio",
                "Handles Luau scripts, project hierarchy, RoStudio MCP calls, and authorized Roblox operations.");
        rbx.permissionLevel = AgentProfile.PERM_WORKSPACE;
        rbx.instructions = "Use RoStudio MCP honestly (check reachability first). Distinguish account auth vs Open Cloud permissions. Never claim publish succeeded without a verified HTTP/tool result.";
        list.add(rbx);

        AgentProfile res = new AgentProfile("research-specialist", "Research Specialist", "Research & Planning",
                "Inspects tools, package catalogs, asset library, and project memory (read-only by default).");
        res.permissionLevel = AgentProfile.PERM_READ_ONLY;
        res.instructions = "Read-only investigation. Summarize real tool/package/asset capabilities and report gaps honestly without making destructive changes.";
        list.add(res);

        return list;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
