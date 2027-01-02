package studio.ocean.app.core;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Lightweight, thread-safe in-process synchronization bus connecting Ocean's
 * subsystems (Main Chat, Playground, ToolMesh, AgentMesh, ProviderHub, OmniRoute,
 * Asset Library, RoStudio, and Ocean Memory) with zero duplicated state.
 */
public final class OceanEventBus {
    public enum Topic {
        AGENTS_CHANGED,
        LEAD_CHANGED,
        TOOLS_CHANGED,
        PROVIDER_CHANGED,
        LIBRARY_CHANGED,
        PROJECT_CHANGED,
        TASK_UPDATED,
        ROSTUDIO_CHANGED,
        MEMORY_UPDATED
    }

    public interface Listener {
        void onEvent(@NonNull Topic topic, @Nullable String entityId, long timestampMs);
    }

    private static final OceanEventBus INSTANCE = new OceanEventBus();
    private final Map<Topic, CopyOnWriteArrayList<Listener>> listeners = new EnumMap<>(Topic.class);
    private final CopyOnWriteArrayList<Listener> globalListeners = new CopyOnWriteArrayList<>();

    private OceanEventBus() {
        for (Topic t : Topic.values()) {
            listeners.put(t, new CopyOnWriteArrayList<>());
        }
    }

    public static OceanEventBus get() {
        return INSTANCE;
    }

    public void subscribe(@NonNull Topic topic, @NonNull Listener listener) {
        CopyOnWriteArrayList<Listener> list = listeners.get(topic);
        if (list != null) list.addIfAbsent(listener);
    }

    public void subscribeAll(@NonNull Listener listener) {
        globalListeners.addIfAbsent(listener);
    }

    public void unsubscribe(@NonNull Listener listener) {
        globalListeners.remove(listener);
        for (CopyOnWriteArrayList<Listener> list : listeners.values()) {
            list.remove(listener);
        }
    }

    public void emit(@NonNull Topic topic, @Nullable String entityId) {
        long now = System.currentTimeMillis();
        CopyOnWriteArrayList<Listener> list = listeners.get(topic);
        if (list != null) {
            for (Listener l : list) {
                try { l.onEvent(topic, entityId, now); } catch (Throwable ignored) {}
            }
        }
        for (Listener l : globalListeners) {
            try { l.onEvent(topic, entityId, now); } catch (Throwable ignored) {}
        }
    }
}
