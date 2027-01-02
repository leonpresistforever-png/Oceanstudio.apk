package studio.ocean.app.core;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Coherent per-project persistent memory store (Ocean Memory).
 * Keeps strict project isolation using shared asset references (never duplicating large binaries).
 * Preserves StudioProjectStore (.ocean scene files) untouched.
 */
public final class OceanMemoryStore {
    private static final Object LOCK = new Object();
    private static final int MAX_TOOL_LOG = 150;
    private static final int MAX_TASK_GRAPHS = 30;
    private static final int MAX_ITERATIONS = 60;
    private static final int MAX_DECISIONS = 100;
    private static final int MAX_BUILDS = 40;
    private static final String DEFAULT_PROJECT_ID = "default";

    private static volatile OceanMemoryStore instance;

    public static synchronized OceanMemoryStore getInstance(@NonNull Context ctx) {
        if (instance == null) {
            instance = new OceanMemoryStore(ctx.getApplicationContext());
        }
        return instance;
    }

    private final File root;
    private final File projectsDir;
    private final File activeFile;

    public OceanMemoryStore(@NonNull Context ctx) {
        this(new File(ctx.getApplicationContext().getFilesDir(), "ocean_memory"));
    }

    /** Constructor accepting an explicit directory so JVM unit tests exercise real persistence. */
    public OceanMemoryStore(@NonNull File rootDir) {
        this.root = rootDir;
        this.projectsDir = new File(root, "projects");
        this.activeFile = new File(root, "active_project.json");
        if (!projectsDir.exists()) projectsDir.mkdirs();
        ensureDefaultProject();
    }

    private void ensureDefaultProject() {
        synchronized (LOCK) {
            if (!projectFile(DEFAULT_PROJECT_ID).isFile()) {
                writeJsonAtomic(projectFile(DEFAULT_PROJECT_ID), emptyProject(DEFAULT_PROJECT_ID, "Default Project"));
            }
            if (!activeFile.isFile()) {
                try {
                    writeJsonAtomic(activeFile, new JSONObject().put("activeProjectId", DEFAULT_PROJECT_ID));
                } catch (Throwable ignored) {}
            }
        }
    }

    @NonNull
    public String getActiveProjectId() {
        synchronized (LOCK) {
            JSONObject o = readJson(activeFile);
            String id = o.optString("activeProjectId", DEFAULT_PROJECT_ID).trim();
            return id.isEmpty() ? DEFAULT_PROJECT_ID : safeId(id);
        }
    }

    public void setActiveProject(@NonNull String projectId, @Nullable String displayName) {
        String safe = safeId(projectId);
        synchronized (LOCK) {
            File pf = projectFile(safe);
            if (!pf.isFile()) {
                writeJsonAtomic(pf, emptyProject(safe, displayName == null || displayName.trim().isEmpty() ? safe : displayName.trim()));
            }
            try {
                writeJsonAtomic(activeFile, new JSONObject()
                        .put("activeProjectId", safe)
                        .put("updatedAt", isoNow()));
            } catch (Throwable ignored) {}
        }
        OceanEventBus.get().emit(OceanEventBus.Topic.PROJECT_CHANGED, safe);
    }

    @NonNull
    public List<JSONObject> listProjects() {
        synchronized (LOCK) {
            List<JSONObject> out = new ArrayList<>();
            File[] files = projectsDir.listFiles((d, n) -> n.endsWith(".json"));
            if (files != null) {
                for (File f : files) {
                    JSONObject o = readJson(f);
                    if (o.has("id")) {
                        try {
                            out.add(new JSONObject()
                                    .put("id", o.optString("id"))
                                    .put("name", o.optString("name", o.optString("id")))
                                    .put("updatedAt", o.optString("updatedAt", ""))
                                    .put("decisions", o.optJSONArray("decisions") == null ? 0 : o.optJSONArray("decisions").length())
                                    .put("assetRefs", o.optJSONArray("assetRefs") == null ? 0 : o.optJSONArray("assetRefs").length()));
                        } catch (Throwable ignored) {}
                    }
                }
            }
            return out;
        }
    }

    @NonNull
    public JSONObject loadProject(@Nullable String projectId) {
        String id = projectId == null || projectId.trim().isEmpty() ? getActiveProjectId() : safeId(projectId);
        synchronized (LOCK) {
            File f = projectFile(id);
            if (!f.isFile()) {
                JSONObject p = emptyProject(id, id);
                writeJsonAtomic(f, p);
                return p;
            }
            return readJson(f);
        }
    }

    public void recordDecision(@Nullable String projectId, @NonNull String topic, @NonNull String decision, @NonNull String source) {
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "decisions");
            arr.put(new JSONObject()
                    .put("topic", topic)
                    .put("decision", decision)
                    .put("source", source)
                    .put("timestamp", isoNow()));
            trimArray(arr, MAX_DECISIONS);
        });
    }

    public void recordAssetRef(@Nullable String projectId, @NonNull String assetId, @NonNull String name,
                               @NonNull String category, int version, boolean approved) {
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "assetRefs");
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !assetId.equals(o.optString("assetId"))) next.put(o);
            }
            next.put(new JSONObject()
                    .put("assetId", assetId)
                    .put("name", name)
                    .put("category", category)
                    .put("version", version)
                    .put("approved", approved)
                    .put("linkedAt", isoNow()));
            proj.put("assetRefs", next);
        });
    }

    public void recordToolExecution(@Nullable String projectId, @NonNull String agentId, @NonNull String toolId,
                                    boolean ok, boolean denied, int durationMs, @NonNull String summary) {
        final String safeSummary = redact(summary);
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "toolExecutionLog");
            arr.put(new JSONObject()
                    .put("agentId", agentId)
                    .put("toolId", toolId)
                    .put("ok", ok)
                    .put("denied", denied)
                    .put("durationMs", durationMs)
                    .put("summary", safeSummary.length() > 400 ? safeSummary.substring(0, 400) : safeSummary)
                    .put("timestamp", isoNow()));
            trimArray(arr, MAX_TOOL_LOG);
        });
    }

    public void recordTaskGraph(@Nullable String projectId, @NonNull JSONObject graphSnapshot) {
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "taskGraphs");
            String runId = graphSnapshot.optString("runId", "");
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && (runId.isEmpty() || !runId.equals(o.optString("runId")))) next.put(o);
            }
            next.put(new JSONObject(graphSnapshot.toString()));
            trimArray(next, MAX_TASK_GRAPHS);
            proj.put("taskGraphs", next);
        });
        OceanEventBus.get().emit(OceanEventBus.Topic.TASK_UPDATED, graphSnapshot.optString("runId", ""));
    }

    public void recordIteration(@Nullable String projectId, @NonNull String assetId, @NonNull String kind,
                                @NonNull String notes, boolean visualVerified) {
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "iterationHistory");
            arr.put(new JSONObject()
                    .put("assetId", assetId)
                    .put("kind", kind)
                    .put("notes", notes)
                    .put("visualVerified", visualVerified)
                    .put("timestamp", isoNow()));
            trimArray(arr, MAX_ITERATIONS);
        });
    }

    public void recordFileRef(@Nullable String projectId, @NonNull String path, @NonNull String source) {
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "projectFileRefs");
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !path.equals(o.optString("path"))) next.put(o);
            }
            next.put(new JSONObject().put("path", path).put("source", source).put("updatedAt", isoNow()));
            trimArray(next, 100);
            proj.put("projectFileRefs", next);
        });
    }

    public void recordBuild(@Nullable String projectId, @NonNull String label, boolean ok, @NonNull String details) {
        mutateProject(projectId, proj -> {
            JSONArray arr = getOrCreateArray(proj, "buildHistory");
            arr.put(new JSONObject()
                    .put("label", label)
                    .put("ok", ok)
                    .put("details", redact(details))
                    .put("timestamp", isoNow()));
            trimArray(arr, MAX_BUILDS);
        });
    }

    @NonNull
    public JSONObject summary(@Nullable String projectId) {
        JSONObject p = loadProject(projectId);
        JSONObject out = new JSONObject();
        try {
            out.put("activeProjectId", getActiveProjectId())
                    .put("projectId", p.optString("id"))
                    .put("name", p.optString("name"))
                    .put("updatedAt", p.optString("updatedAt"))
                    .put("decisions", p.optJSONArray("decisions") == null ? new JSONArray() : p.optJSONArray("decisions"))
                    .put("assetRefCount", len(p, "assetRefs"))
                    .put("taskGraphCount", len(p, "taskGraphs"))
                    .put("toolLogCount", len(p, "toolExecutionLog"))
                    .put("iterationCount", len(p, "iterationHistory"))
                    .put("fileRefCount", len(p, "projectFileRefs"))
                    .put("buildCount", len(p, "buildHistory"));
        } catch (Throwable ignored) {}
        return out;
    }

    @NonNull
    public JSONArray recentToolLog(@Nullable String projectId, int limit) {
        JSONObject p = loadProject(projectId);
        JSONArray src = p.optJSONArray("toolExecutionLog");
        JSONArray out = new JSONArray();
        if (src == null) return out;
        int start = Math.max(0, src.length() - Math.max(1, limit));
        for (int i = src.length() - 1; i >= start; i--) out.put(src.opt(i));
        return out;
    }

    @NonNull
    public JSONArray recentTaskGraphs(@Nullable String projectId, int limit) {
        JSONObject p = loadProject(projectId);
        JSONArray src = p.optJSONArray("taskGraphs");
        JSONArray out = new JSONArray();
        if (src == null) return out;
        int start = Math.max(0, src.length() - Math.max(1, limit));
        for (int i = src.length() - 1; i >= start; i--) out.put(src.opt(i));
        return out;
    }

    private interface Mutator { void apply(JSONObject proj) throws Exception; }

    private void mutateProject(@Nullable String projectId, Mutator m) {
        String id = projectId == null || projectId.trim().isEmpty() ? getActiveProjectId() : safeId(projectId);
        synchronized (LOCK) {
            File f = projectFile(id);
            JSONObject proj = f.isFile() ? readJson(f) : emptyProject(id, id);
            try {
                m.apply(proj);
                proj.put("updatedAt", isoNow());
                writeJsonAtomic(f, proj);
            } catch (Throwable ignored) {}
        }
        OceanEventBus.get().emit(OceanEventBus.Topic.MEMORY_UPDATED, id);
    }

    private File projectFile(String id) {
        return new File(projectsDir, safeId(id) + ".json");
    }

    private static JSONObject emptyProject(String id, String name) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", safeId(id))
                    .put("name", name)
                    .put("createdAt", isoNow())
                    .put("updatedAt", isoNow())
                    .put("settings", new JSONObject())
                    .put("decisions", new JSONArray())
                    .put("assetRefs", new JSONArray())
                    .put("taskGraphs", new JSONArray())
                    .put("toolExecutionLog", new JSONArray())
                    .put("iterationHistory", new JSONArray())
                    .put("projectFileRefs", new JSONArray())
                    .put("buildHistory", new JSONArray());
        } catch (Throwable ignored) {}
        return o;
    }

    private static int len(JSONObject o, String key) {
        JSONArray a = o.optJSONArray(key);
        return a == null ? 0 : a.length();
    }

    private static JSONArray getOrCreateArray(JSONObject o, String key) throws Exception {
        JSONArray a = o.optJSONArray(key);
        if (a == null) { a = new JSONArray(); o.put(key, a); }
        return a;
    }

    private static void trimArray(JSONArray a, int max) {
        if (a.length() <= max) return;
        int drop = a.length() - max;
        for (int i = 0; i < drop; i++) a.remove(0);
    }

    private static String safeId(String raw) {
        String s = raw == null ? "" : raw.trim().replaceAll("[^A-Za-z0-9._-]+", "_");
        if (s.isEmpty()) return DEFAULT_PROJECT_ID;
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    private static String redact(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)(bearer\\s+|sk-|gsk_|AIza|\\.ROBLOSECURITY=)[^\\s\"';]+", "$1[redacted]");
    }

    private static JSONObject readJson(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096]; int n;
            while ((n = fis.read(b)) >= 0) buf.write(b, 0, n);
            return new JSONObject(buf.toString("UTF-8"));
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void writeJsonAtomic(File f, JSONObject o) {
        try {
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                fos.write(o.toString(2).getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream fos = new FileOutputStream(f, false)) {
                    fos.write(o.toString(2).getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                tmp.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static String isoNow() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }
}
