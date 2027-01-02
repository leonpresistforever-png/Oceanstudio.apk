package studio.ocean.app.agents;

import androidx.annotation.NonNull;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Editable configuration and live runtime state for one user-controlled agent profile.
 */
public final class AgentProfile {
    public static final String PERM_READ_ONLY = "read_only";
    public static final String PERM_WORKSPACE = "workspace";
    public static final String PERM_FULL = "full_authorized";

    public final String id;
    public String displayName;
    public String role;
    public String description;
    public String providerId;      // "" = auto/default Lead route
    public String model;           // "" = provider's active model
    public String instructions;
    public boolean enabled;
    public boolean allowDelegation;
    public int maxDelegationDepth;
    public String permissionLevel; // read_only | workspace | full_authorized
    public List<String> allowedTools = new ArrayList<>(); // empty = all globally permitted tools matching permissionLevel
    public List<String> deniedTools = new ArrayList<>();  // explicit deny always wins
    // Runtime status fields (not silently faked)
    public volatile String status = "idle"; // idle | running | paused | stopped | error
    public volatile String currentTask = "";
    public volatile String lastOutput = "";
    public volatile long lastActivityMs = 0L;

    public AgentProfile(@NonNull String id, @NonNull String displayName, @NonNull String role, @NonNull String description) {
        this.id = id;
        this.displayName = displayName;
        this.role = role;
        this.description = description;
        this.providerId = "";
        this.model = "";
        this.instructions = "";
        this.enabled = true;
        this.allowDelegation = false;
        this.maxDelegationDepth = 1;
        this.permissionLevel = PERM_WORKSPACE;
    }

    public boolean isToolAllowedByProfile(@NonNull String toolId, boolean isMutatingTool) {
        if (!enabled) return false;
        if (deniedTools.contains(toolId)) return false;
        if (PERM_READ_ONLY.equals(permissionLevel) && isMutatingTool) return false;
        if (!allowedTools.isEmpty() && !allowedTools.contains(toolId)) return false;
        return true;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id)
                    .put("displayName", displayName)
                    .put("role", role)
                    .put("description", description)
                    .put("providerId", providerId == null ? "" : providerId)
                    .put("model", model == null ? "" : model)
                    .put("instructions", instructions == null ? "" : instructions)
                    .put("enabled", enabled)
                    .put("allowDelegation", allowDelegation)
                    .put("maxDelegationDepth", maxDelegationDepth)
                    .put("permissionLevel", permissionLevel == null ? PERM_WORKSPACE : permissionLevel)
                    .put("allowedTools", new JSONArray(allowedTools))
                    .put("deniedTools", new JSONArray(deniedTools))
                    .put("status", status)
                    .put("currentTask", currentTask)
                    .put("lastOutput", lastOutput)
                    .put("lastActivityMs", lastActivityMs);
        } catch (Throwable ignored) {}
        return o;
    }

    public static AgentProfile fromJson(JSONObject o) {
        String id = o.optString("id", "agent");
        AgentProfile p = new AgentProfile(
                id,
                o.optString("displayName", id),
                o.optString("role", "Generalist"),
                o.optString("description", "")
        );
        p.providerId = o.optString("providerId", "");
        p.model = o.optString("model", "");
        p.instructions = o.optString("instructions", "");
        p.enabled = o.optBoolean("enabled", true);
        p.allowDelegation = o.optBoolean("allowDelegation", false);
        p.maxDelegationDepth = Math.max(0, Math.min(3, o.optInt("maxDelegationDepth", 1)));
        p.permissionLevel = o.optString("permissionLevel", PERM_WORKSPACE);
        JSONArray a = o.optJSONArray("allowedTools");
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                String t = a.optString(i, "").trim();
                if (!t.isEmpty() && !p.allowedTools.contains(t)) p.allowedTools.add(t);
            }
        }
        JSONArray d = o.optJSONArray("deniedTools");
        if (d != null) {
            for (int i = 0; i < d.length(); i++) {
                String t = d.optString(i, "").trim();
                if (!t.isEmpty() && !p.deniedTools.contains(t)) p.deniedTools.add(t);
            }
        }
        p.status = o.optString("status", "idle");
        p.currentTask = o.optString("currentTask", "");
        p.lastOutput = o.optString("lastOutput", "");
        p.lastActivityMs = o.optLong("lastActivityMs", 0L);
        return p;
    }
}
