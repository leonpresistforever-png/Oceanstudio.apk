package studio.ocean.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Shared persisted conversation log synchronizing Ocean's Main Chat and Playground (Roblox) Chat.
 * Both screens observe updates live so user prompts, tool executions, and assistant replies stay unified.
 */
public final class OceanSharedChatStore {
    public interface Listener {
        void onChatEntryAdded(@NonNull Entry entry);
        void onChatCleared();
    }

    public static final class Entry {
        public final String id;
        public final String role;    // "user" | "assistant" | "tool" | "error"
        public final String source;  // "main" | "playground"
        public final String toolName;
        public final String text;
        public final long timestampMs;

        public Entry(String id, String role, String source, String toolName, String text, long timestampMs) {
            this.id = id;
            this.role = role;
            this.source = source;
            this.toolName = toolName == null ? "" : toolName;
            this.text = text == null ? "" : text;
            this.timestampMs = timestampMs;
        }

        public JSONObject toJson() {
            try {
                return new JSONObject()
                        .put("id", id)
                        .put("role", role)
                        .put("source", source)
                        .put("toolName", toolName)
                        .put("text", text)
                        .put("timestampMs", timestampMs);
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }

        public static Entry fromJson(JSONObject o) {
            return new Entry(
                    o.optString("id", UUID.randomUUID().toString()),
                    o.optString("role", "assistant"),
                    o.optString("source", "main"),
                    o.optString("toolName", ""),
                    o.optString("text", ""),
                    o.optLong("timestampMs", System.currentTimeMillis())
            );
        }
    }

    private static final int MAX_ENTRIES = 120;
    private static volatile OceanSharedChatStore instance;

    public static synchronized OceanSharedChatStore getInstance(@NonNull Context ctx) {
        if (instance == null) {
            instance = new OceanSharedChatStore(ctx.getApplicationContext());
        }
        return instance;
    }

    private final File file;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<Entry> entries = new ArrayList<>();

    private OceanSharedChatStore(@NonNull Context app) {
        this.file = new File(app.getFilesDir(), "ocean_shared_chat.json");
        load();
    }

    public void addListener(@NonNull Listener listener) {
        listeners.addIfAbsent(listener);
    }

    public void removeListener(@NonNull Listener listener) {
        listeners.remove(listener);
    }

    public synchronized List<Entry> list() {
        return new ArrayList<>(entries);
    }

    public Entry append(@NonNull String role, @NonNull String source, @NonNull String toolName, @NonNull String text) {
        String clipped = text.length() > 12000 ? text.substring(0, 12000) + "\n…[truncated]" : text;
        Entry entry = new Entry(UUID.randomUUID().toString(), role, source, toolName, clipped, System.currentTimeMillis());
        synchronized (this) {
            entries.add(entry);
            while (entries.size() > MAX_ENTRIES) {
                entries.remove(0);
            }
            persistLocked();
        }
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try {
                    l.onChatEntryAdded(entry);
                } catch (Throwable ignored) {}
            }
        });
        return entry;
    }

    public void clear() {
        synchronized (this) {
            entries.clear();
            persistLocked();
        }
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try {
                    l.onChatCleared();
                } catch (Throwable ignored) {}
            }
        });
    }

    private synchronized void load() {
        if (!file.isFile()) return;
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = fis.read(b)) >= 0) buf.write(b, 0, n);
            JSONArray arr = new JSONArray(buf.toString("UTF-8"));
            entries.clear();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) entries.add(Entry.fromJson(o));
            }
        } catch (Throwable ignored) {}
    }

    private void persistLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (Entry e : entries) arr.put(e.toJson());
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                tmp.delete();
            }
        } catch (Throwable ignored) {}
    }
}
