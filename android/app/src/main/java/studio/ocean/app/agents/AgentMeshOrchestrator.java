package studio.ocean.app.agents;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pure Java multi-agent task graph coordinator (AgentMesh).
 * Decoupled from Android UI so real parallel execution, dependency waits, cycle detection,
 * concurrency limits, delegation depth caps, budgets, pause/resume, and cancellation are
 * directly testable on the JVM.
 */
public final class AgentMeshOrchestrator {
    public static final class TaskNode {
        public final String id;
        public final String agentId;
        public final String description;
        public final List<String> dependsOn;
        public final int depth;
        public volatile String status = "pending"; // pending | waiting | running | paused | completed | failed | cancelled
        public volatile String result = "";
        public volatile String error = "";
        public volatile long startedMs = 0L;
        public volatile long finishedMs = 0L;

        public TaskNode(String id, String agentId, String description, List<String> dependsOn, int depth) {
            this.id = id;
            this.agentId = agentId;
            this.description = description;
            this.dependsOn = dependsOn == null ? Collections.emptyList() : new ArrayList<>(dependsOn);
            this.depth = depth;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id)
                        .put("agentId", agentId)
                        .put("description", description)
                        .put("dependsOn", new JSONArray(dependsOn))
                        .put("depth", depth)
                        .put("status", status)
                        .put("result", result)
                        .put("error", error)
                        .put("startedMs", startedMs)
                        .put("finishedMs", finishedMs);
            } catch (Throwable ignored) {}
            return o;
        }
    }

    public interface TaskExecutor {
        String run(@NonNull AgentProfile agent, @NonNull TaskNode node,
                   @NonNull Map<String, String> dependencyOutputs,
                   @NonNull AtomicBoolean cancelled) throws Exception;
    }

    public interface ProgressListener {
        void onGraphUpdated(@NonNull JSONObject graphSnapshot);
    }

    private final AgentMeshStore.Settings settings;
    private final Map<String, AgentProfile> agentsById = new HashMap<>();
    private final String runId = "run-" + UUID.randomUUID().toString().substring(0, 8);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicInteger toolCallsUsed = new AtomicInteger(0);
    private final List<TaskNode> nodes = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, String> outputs = new ConcurrentHashMap<>();
    private final Set<String> stoppedAgents = ConcurrentHashMap.newKeySet();

    public AgentMeshOrchestrator(@NonNull AgentMeshStore.Settings settings, @NonNull List<AgentProfile> profiles) {
        this.settings = settings;
        for (AgentProfile p : profiles) agentsById.put(p.id, p);
    }

    public String getRunId() { return runId; }
    public void cancel() { cancelled.set(true); paused.set(false); }
    public void pause() { paused.set(true); }
    public void resume() { paused.set(false); }
    public void stopAgent(@NonNull String agentId) { stoppedAgents.add(agentId); }
    public void resumeAgent(@NonNull String agentId) { stoppedAgents.remove(agentId); }
    public boolean tryConsumeToolBudget() { return toolCallsUsed.incrementAndGet() <= settings.taskBudgetMaxToolCalls; }

    public boolean canDelegate(@NonNull AgentProfile caller, int currentDepth) {
        if (!settings.subAgentsEnabled) return false;
        if (!AgentMeshStore.MODE_MULTI.equals(settings.executionMode)) return false;
        if (currentDepth >= settings.maxDelegationDepth) return false;
        if (currentDepth > 0 && !settings.allowFurtherDelegation) return false;
        if (!caller.allowDelegation && currentDepth > 0) return false;
        return currentDepth < caller.maxDelegationDepth;
    }

    @NonNull
    public JSONObject executeGraph(@NonNull List<TaskNode> plan,
                                   @NonNull TaskExecutor executor,
                                   @Nullable ProgressListener listener,
                                   int perTaskTimeoutSec) throws Exception {
        if (plan.isEmpty()) throw new IllegalArgumentException("Empty task graph");
        if (!settings.subAgentsEnabled || !AgentMeshStore.MODE_MULTI.equals(settings.executionMode)) {
            if (plan.size() > 1) {
                throw new IllegalStateException("Sub-agents are disabled or Single-Agent mode is active; multi-agent delegation refused.");
            }
        }
        if (plan.size() > settings.maxActiveSubAgents + 1) {
            throw new IllegalStateException("Task graph exceeds user maxActiveSubAgents limit (" + settings.maxActiveSubAgents + ").");
        }
        detectCyclesAndDupes(plan);
        nodes.clear();
        nodes.addAll(plan);

        int poolSize = Math.max(1, Math.min(settings.maxConcurrentAgents, plan.size()));
        Semaphore concurrency = new Semaphore(poolSize);
        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        Set<String> pending = new HashSet<>();
        Map<String, TaskNode> byId = new HashMap<>();
        Map<String, Future<Void>> running = new HashMap<>();
        for (TaskNode n : plan) { pending.add(n.id); byId.put(n.id, n); }
        emit(listener);

        try {
            while (!pending.isEmpty() || !running.isEmpty()) {
                if (cancelled.get()) {
                    for (TaskNode n : plan) {
                        if ("pending".equals(n.status) || "waiting".equals(n.status) || "running".equals(n.status)) {
                            n.status = "cancelled";
                        }
                    }
                    for (Future<Void> f : running.values()) f.cancel(true);
                    pending.clear();
                    running.clear();
                    break;
                }

                // Wait while globally paused
                while (paused.get() && !cancelled.get()) {
                    Thread.sleep(100);
                }

                // Harvest completed futures
                List<String> doneKeys = new ArrayList<>();
                for (Map.Entry<String, Future<Void>> e : running.entrySet()) {
                    if (e.getValue().isDone()) doneKeys.add(e.getKey());
                }
                for (String k : doneKeys) running.remove(k);

                // Launch ready tasks
                List<String> started = new ArrayList<>();
                for (String id : pending) {
                    TaskNode n = byId.get(id);
                    if (n == null) { started.add(id); continue; }
                    if (n.depth > settings.maxDelegationDepth) {
                        n.status = "failed";
                        n.error = "Exceeded maxDelegationDepth (" + settings.maxDelegationDepth + ")";
                        started.add(id);
                        continue;
                    }
                    if (stoppedAgents.contains(n.agentId)) {
                        n.status = "cancelled";
                        n.error = "Agent stopped by user";
                        started.add(id);
                        continue;
                    }
                    AgentProfile profile = agentsById.get(n.agentId);
                    if (profile == null || !profile.enabled) {
                        n.status = "failed";
                        n.error = profile == null ? ("Unknown agent: " + n.agentId) : ("Agent '" + profile.displayName + "' is disabled by user");
                        started.add(id);
                        continue;
                    }
                    boolean depsFailed = false;
                    boolean depsReady = true;
                    Map<String, String> depMap = new HashMap<>();
                    for (String dep : n.dependsOn) {
                        TaskNode dn = byId.get(dep);
                        if (dn == null) { depsFailed = true; n.error = "Missing dependency: " + dep; break; }
                        if ("failed".equals(dn.status) || "cancelled".equals(dn.status)) {
                            depsFailed = true;
                            n.error = "Dependency '" + dep + "' did not complete (" + dn.status + ")";
                            break;
                        }
                        if (!"completed".equals(dn.status)) {
                            depsReady = false;
                        } else {
                            depMap.put(dep, outputs.getOrDefault(dep, ""));
                        }
                    }
                    if (depsFailed) {
                        n.status = "failed";
                        started.add(id);
                        continue;
                    }
                    if (!depsReady) {
                        n.status = "waiting";
                        continue;
                    }
                    if (!concurrency.tryAcquire()) continue;

                    started.add(id);
                    n.status = "running";
                    n.startedMs = System.currentTimeMillis();
                    Callable<Void> job = () -> {
                        try {
                            long deadline = System.currentTimeMillis() + Math.max(5, perTaskTimeoutSec) * 1000L;
                            String res = executor.run(profile, n, depMap, cancelled);
                            if (System.currentTimeMillis() > deadline) {
                                n.status = "failed";
                                n.error = "Task timed out after " + perTaskTimeoutSec + "s";
                            } else if (cancelled.get() || stoppedAgents.contains(n.agentId)) {
                                n.status = "cancelled";
                                n.error = "Stopped by user";
                            } else {
                                n.result = res == null ? "" : res;
                                n.status = "completed";
                                outputs.put(n.id, n.result);
                            }
                        } catch (Throwable t) {
                            n.status = cancelled.get() ? "cancelled" : "failed";
                            n.error = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                        } finally {
                            n.finishedMs = System.currentTimeMillis();
                            concurrency.release();
                            emit(listener);
                        }
                        return null;
                    };
                    running.put(id, pool.submit(job));
                }
                pending.removeAll(started);
                emit(listener);
                if (!pending.isEmpty() || !running.isEmpty()) Thread.sleep(25);
            }
        } finally {
            pool.shutdownNow();
            try { pool.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
        return snapshot();
    }

    private void detectCyclesAndDupes(List<TaskNode> plan) {
        Set<String> ids = new HashSet<>();
        Map<String, List<String>> deps = new HashMap<>();
        for (TaskNode n : plan) {
            if (!ids.add(n.id)) throw new IllegalArgumentException("Duplicate task id: " + n.id);
            deps.put(n.id, n.dependsOn);
        }
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        for (String id : ids) {
            dfsCycle(id, deps, visiting, visited);
        }
    }

    private void dfsCycle(String id, Map<String, List<String>> deps, Set<String> visiting, Set<String> visited) {
        if (visited.contains(id)) return;
        if (!visiting.add(id)) throw new IllegalArgumentException("Cyclic dependency detected at task: " + id);
        for (String d : deps.getOrDefault(id, Collections.emptyList())) {
            if (deps.containsKey(d)) dfsCycle(d, deps, visiting, visited);
        }
        visiting.remove(id);
        visited.add(id);
    }

    @NonNull
    public JSONObject snapshot() {
        JSONArray arr = new JSONArray();
        for (TaskNode n : nodes) arr.put(n.toJson());
        JSONObject o = new JSONObject();
        try {
            o.put("runId", runId)
                    .put("mode", settings.executionMode)
                    .put("subAgentsEnabled", settings.subAgentsEnabled)
                    .put("maxConcurrent", settings.maxConcurrentAgents)
                    .put("maxDepth", settings.maxDelegationDepth)
                    .put("toolCallsUsed", toolCallsUsed.get())
                    .put("toolBudget", settings.taskBudgetMaxToolCalls)
                    .put("cancelled", cancelled.get())
                    .put("paused", paused.get())
                    .put("tasks", arr);
        } catch (Throwable ignored) {}
        return o;
    }

    private void emit(@Nullable ProgressListener listener) {
        if (listener != null) {
            try { listener.onGraphUpdated(snapshot()); } catch (Throwable ignored) {}
        }
    }
}
