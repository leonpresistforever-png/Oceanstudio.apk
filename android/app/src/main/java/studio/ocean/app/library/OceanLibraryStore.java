package studio.ocean.app.library;

import android.content.Context;
import android.graphics.BitmapFactory;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.OceanPaths;

/**
 * Persistent on-disk Ocean Asset Library shared between the Android app UI,
 * Ocean Terminal CLI, Ocean Flare VFX tools, and the Ocean MCP Server.
 * Stored under <filesDir>/home/library with index.json.
 */
public final class OceanLibraryStore {
    private static final Object LOCK = new Object();
    private final File root;
    private final File indexFile;

    public OceanLibraryStore(Context context) {
        this(new File(new OceanPaths(context).home(), "library"));
    }

    public OceanLibraryStore(File root) {
        this.root = root;
        this.indexFile = new File(root, "index.json");
    }

    public File root() {
        if (!root.isDirectory()) {
            root.mkdirs();
        }
        return root;
    }

    public static String categorize(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".avif")) {
            return "2d-texture";
        }
        if (lower.endsWith(".obj") || lower.endsWith(".glb") || lower.endsWith(".gltf")
                || lower.endsWith(".stl") || lower.endsWith(".fbx")) {
            return "3d-mesh";
        }
        if (lower.endsWith(".luau") || lower.endsWith(".lua")) {
            return "vfx-script";
        }
        if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".gif")) {
            return "media";
        }
        return "other";
    }

    public List<JSONObject> list(String categoryFilter) {
        synchronized (LOCK) {
            JSONArray arr = readIndexArray();
            List<JSONObject> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                if (categoryFilter == null || categoryFilter.isEmpty() || "all".equals(categoryFilter)
                        || categoryFilter.equals(item.optString("category"))) {
                    out.add(item);
                }
            }
            return out;
        }
    }

    public JSONObject get(String id) {
        synchronized (LOCK) {
            JSONArray arr = readIndexArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null && id.equals(item.optString("id"))) {
                    return item;
                }
            }
            return null;
        }
    }

    public JSONObject save(File source, String displayName, String category, JSONArray tags) throws Exception {
        if (source == null || !source.isFile()) {
            throw new IOException("Source asset file does not exist: " + source);
        }
        root();
        byte[] bytes = readAll(source);
        String sha256 = sha256Hex(bytes);
        String original = source.getName();
        int dot = original.lastIndexOf('.');
        String ext = dot >= 0 ? original.substring(dot).toLowerCase(Locale.ROOT) : ".bin";
        String base = (displayName == null || displayName.trim().isEmpty())
                ? (dot >= 0 ? original.substring(0, dot) : original)
                : displayName.trim();
        String safeBase = base.replaceAll("[^A-Za-z0-9._-]+", "_");
        if (safeBase.length() > 48) safeBase = safeBase.substring(0, 48);
        String id = "asset-" + System.currentTimeMillis() + "-" + sha256.substring(0, 8);
        String storedName = id + "_" + safeBase + ext;
        File stored = new File(root, storedName);
        writeAll(stored, bytes);

        String resolvedCategory = (category == null || category.trim().isEmpty()) ? categorize(original) : category.trim();
        JSONObject record = new JSONObject();
        record.put("id", id);
        record.put("name", displayName == null || displayName.trim().isEmpty() ? original : displayName.trim());
        record.put("category", resolvedCategory);
        record.put("filename", storedName);
        record.put("path", stored.getAbsolutePath());
        record.put("sourcePath", source.getAbsolutePath());
        record.put("size", bytes.length);
        record.put("sha256", sha256);
        record.put("tags", tags == null ? new JSONArray() : tags);
        record.put("createdAt", isoNow());

        if ("2d-texture".equals(resolvedCategory)) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(stored.getAbsolutePath(), opts);
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                record.put("width", opts.outWidth);
                record.put("height", opts.outHeight);
            }
        } else if (ext.equals(".obj")) {
            int[] counts = countObj(stored);
            record.put("vertices", counts[0]);
            record.put("triangles", counts[1]);
        }

        synchronized (LOCK) {
            JSONArray existing = readIndexArray();
            JSONArray next = new JSONArray();
            next.put(record);
            for (int i = 0; i < existing.length(); i++) {
                next.put(existing.opt(i));
            }
            writeIndexArray(next);
        }
        studio.ocean.app.core.OceanEventBus.get().emit(studio.ocean.app.core.OceanEventBus.Topic.LIBRARY_CHANGED, id);
        return record;
    }

    /**
     * Non-destructive versioned save: never overwrites approved assets, tracks project association,
     * parentAssetId, dependencies, and bumps version monotonically per displayName + category.
     */
    public JSONObject saveVersioned(Context ctx, File source, String displayName, String category,
                                    JSONArray tags, String projectId, String parentAssetId,
                                    JSONArray dependencies, boolean approved) throws Exception {
        String resolvedName = (displayName == null || displayName.trim().isEmpty()) ? source.getName() : displayName.trim();
        String resolvedCat = (category == null || category.trim().isEmpty()) ? categorize(source.getName()) : category.trim();
        int maxVersion = 0;
        synchronized (LOCK) {
            JSONArray existing = readIndexArray();
            for (int i = 0; i < existing.length(); i++) {
                JSONObject o = existing.optJSONObject(i);
                if (o == null) continue;
                if (resolvedName.equalsIgnoreCase(o.optString("name")) && resolvedCat.equalsIgnoreCase(o.optString("category"))) {
                    maxVersion = Math.max(maxVersion, o.optInt("version", 1));
                }
            }
        }
        int nextVersion = maxVersion + 1;
        JSONObject record = save(source, resolvedName, resolvedCat, tags);
        String activePid = (projectId == null || projectId.trim().isEmpty())
                ? studio.ocean.app.core.OceanMemoryStore.getInstance(ctx).getActiveProjectId()
                : projectId.trim();
        record.put("version", nextVersion);
        record.put("projectId", activePid);
        record.put("parentAssetId", parentAssetId == null ? "" : parentAssetId);
        record.put("dependencies", dependencies == null ? new JSONArray() : dependencies);
        record.put("approved", approved);
        synchronized (LOCK) {
            JSONArray arr = readIndexArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && record.optString("id").equals(o.optString("id"))) {
                    arr.put(i, record);
                    break;
                }
            }
            writeIndexArray(arr);
        }
        studio.ocean.app.core.OceanMemoryStore.getInstance(ctx).recordAssetRef(
                activePid, record.optString("id"), resolvedName, resolvedCat, nextVersion, approved);
        studio.ocean.app.core.OceanEventBus.get().emit(studio.ocean.app.core.OceanEventBus.Topic.LIBRARY_CHANGED, record.optString("id"));
        return record;
    }

    public List<JSONObject> search(String query, String category) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<JSONObject> all = list(category == null || category.trim().isEmpty() ? "all" : category);
        if (q.isEmpty()) return all;
        List<JSONObject> hits = new ArrayList<>();
        for (JSONObject o : all) {
            String hay = (o.optString("name", "") + " " + o.optString("category", "") + " " + o.optString("tags", "")).toLowerCase(Locale.ROOT);
            if (hay.contains(q)) hits.add(o);
        }
        return hits;
    }

    /**
     * Scans Ocean Terminal workspace directories (~, ~/projects, ~/assets) for
     * PNG/JPG/WebP/OBJ/GLB/GLTF/STL/Luau assets and registers any new files into index.json
     * (deduplicated by SHA-256) so Terminal creations appear automatically in Library & Playground.
     */
    public int scanAndSyncWorkspace(Context context) {
        if (context == null) return 0;
        OceanPaths paths = new OceanPaths(context);
        File[] roots = { paths.home(), new File(paths.home(), "projects"), new File(paths.home(), "assets") };
        java.util.Set<String> knownSha = new java.util.HashSet<>();
        java.util.Set<String> knownSrc = new java.util.HashSet<>();
        for (JSONObject item : list("all")) {
            String s = item.optString("sha256", "");
            if (!s.isEmpty()) knownSha.add(s);
            String sp = item.optString("sourcePath", "");
            if (!sp.isEmpty()) knownSrc.add(sp);
        }
        int added = 0;
        String libPath = root().getAbsolutePath();
        for (File dir : roots) {
            if (dir == null || !dir.isDirectory()) continue;
            added += scanDir(dir, libPath, 0, knownSha, knownSrc);
        }
        return added;
    }

    private int scanDir(File dir, String libPath, int depth, java.util.Set<String> knownSha, java.util.Set<String> knownSrc) {
        if (depth > 3) return 0;
        String abs = dir.getAbsolutePath();
        if (abs.equals(libPath) || abs.startsWith(libPath + File.separator)) return 0;
        String dName = dir.getName();
        if (dName.startsWith(".") || "node_modules".equals(dName) || "usr".equals(dName)) return 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        int added = 0;
        for (File f : children) {
            if (f.isDirectory()) {
                added += scanDir(f, libPath, depth + 1, knownSha, knownSrc);
                continue;
            }
            if (!f.isFile() || f.length() == 0 || f.length() > 32L * 1024L * 1024L) continue;
            String cat = categorize(f.getName());
            if ("other".equals(cat)) continue;
            if (knownSrc.contains(f.getAbsolutePath())) continue;
            try {
                byte[] bytes = readAll(f);
                String sha = sha256Hex(bytes);
                if (knownSha.contains(sha)) {
                    knownSrc.add(f.getAbsolutePath());
                    continue;
                }
                JSONArray tags = new JSONArray().put("terminal-sync").put(cat);
                save(f, f.getName(), cat, tags);
                knownSha.add(sha);
                knownSrc.add(f.getAbsolutePath());
                added++;
            } catch (Throwable ignored) {}
        }
        return added;
    }

    public boolean delete(String id) {
        synchronized (LOCK) {
            JSONArray existing = readIndexArray();
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < existing.length(); i++) {
                JSONObject item = existing.optJSONObject(i);
                if (item != null && id.equals(item.optString("id"))) {
                    String path = item.optString("path");
                    if (!path.isEmpty()) {
                        File f = new File(path);
                        if (f.getParentFile() != null && f.getParentFile().equals(root) && f.isFile()) {
                            f.delete();
                        }
                    }
                    removed = true;
                } else {
                    next.put(existing.opt(i));
                }
            }
            if (removed) {
                try {
                    writeIndexArray(next);
                } catch (IOException ignored) {
                }
            }
            return removed;
        }
    }

    private JSONArray readIndexArray() {
        if (!indexFile.isFile()) return new JSONArray();
        try {
            byte[] data = readAll(indexFile);
            return new JSONArray(new String(data, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    private void writeIndexArray(JSONArray arr) throws IOException {
        root();
        final byte[] payload;
        try {
            payload = (arr.toString(2) + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (org.json.JSONException e) {
            throw new IOException("Failed to serialize library index", e);
        }
        File tmp = new File(root, "index.json.tmp");
        writeAll(tmp, payload);
        if (!tmp.renameTo(indexFile)) {
            writeAll(indexFile, payload);
            tmp.delete();
        }
    }

    private static int[] countObj(File file) {
        int verts = 0;
        int tris = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("v ")) verts++;
                else if (line.startsWith("f ")) {
                    String[] parts = line.substring(2).trim().split("\\s+");
                    if (parts.length >= 3) tris += parts.length - 2;
                }
            }
        } catch (Throwable ignored) {
        }
        return new int[]{verts, tris};
    }

    private static byte[] readAll(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeAll(File file, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.flush();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String isoNow() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date());
    }
}
