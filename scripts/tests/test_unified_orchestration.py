#!/usr/bin/env python3
"""
Phase F Verification Suite: Ocean Unified AI Orchestration & Integration
Tests real compiled JVM classes:
  - AgentProfile (read_only vs workspace vs deniedTools vs enabled)
  - AgentMeshStore (1..3 Lead Models, custom agents, persistence, tool perms)
  - AgentMeshOrchestrator (single-agent guard, parallel DAG, sequential deps,
    concurrency semaphore, depth limits, cycle detection, tool budget, stop/cancel, disabled agent)
  - OceanEventBus (real-time notifications)
  - Zero com.termux / zero AlertDialog in AgentControlCenterActivity / static contracts
"""
import pathlib
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
JAVA = ROOT / "android/app/src/main/java/studio/ocean/app"


def assert_true(cond, msg):
    if not cond:
        raise AssertionError("FAIL: " + msg)
    print("  PASS:", msg)


def find_json_jar():
    candidates = [
        ROOT / "json.jar",
        *pathlib.Path("/tmp").glob("**/json-*.jar"),
        *pathlib.Path.home().glob(".gradle/**/json-*.jar"),
    ]
    for c in candidates:
        if c.is_file():
            return c
    # Fetch official org.json jar once into /tmp if absent
    import urllib.request
    dst = pathlib.Path("/tmp/ocean-test-json-20240303.jar")
    if not dst.is_file():
        urllib.request.urlretrieve(
            "https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar",
            dst,
        )
    return dst


def test_static_contracts():
    print("=== 1. Static Architecture & Zero-Termux Contracts ===")
    required = [
        "core/OceanEventBus.java",
        "core/OceanMemoryStore.java",
        "core/OceanFlareRunner.java",
        "core/OceanToolMesh.java",
        "agents/AgentProfile.java",
        "agents/AgentMeshStore.java",
        "agents/AgentMeshOrchestrator.java",
        "agents/OmniRoutePolicy.java",
        "agents/AgentControlCenterActivity.java",
        "rostudio/RoStudioBridge.java",
        "OceanSharedChatStore.java",
        "OceanConnectedToolBridge.java",
    ]
    for rel in required:
        p = JAVA / rel
        assert_true(p.is_file(), f"Exists: {rel}")
        txt = p.read_text(encoding="utf-8")
        assert_true("com.termux" not in txt.lower(), f"Zero com.termux in {rel}")

    cc = (JAVA / "agents/AgentControlCenterActivity.java").read_text(encoding="utf-8")
    assert_true("AlertDialog" not in cc, "Zero AlertDialog in AgentControlCenterActivity")
    assert_true("leadAgentIds" in cc and "Maximum 3 Lead Models" in cc, "Supports up to 3 Lead Models in UI")

    tm = (JAVA / "core/OceanToolMesh.java").read_text(encoding="utf-8")
    for tool in [
        "flare_bake_texture", "flare_bake_mesh", "flare_alpha", "flare_luau",
        "viewport_render", "viewport_control", "viewport_screenshot",
        "library_search", "library_get", "library_save_versioned", "library_send_to_rostudio",
        "terminal_pkg_search", "terminal_pkg_info", "terminal_pkg_install",
        "roblox_status", "memory_summary", "memory_record_decision",
        "open_rostudio", "rostudio_mcp", "list_connected_tools", "call_provider_tool",
    ]:
        assert_true(f'"{tool}"' in tm, f"ToolMesh registers real tool '{tool}'")

    runner = (JAVA / "OceanAgentRunner.java").read_text(encoding="utf-8")
    assert_true("OmniRoutePolicy" in runner, "OceanAgentRunner routes via OmniRoutePolicy")
    assert_true("OceanToolMesh.isPermitted" in runner, "OceanAgentRunner gates every tool via OceanToolMesh")
    assert_true("executeDelegationGraph" in runner, "OceanAgentRunner runs real AgentMeshOrchestrator DAG")

    mcp = (JAVA / "mcp/OceanMcpHostService.java").read_text(encoding="utf-8")
    assert_true("OceanFlareRunner.run" in mcp, "OceanMcpHostService reuses OceanFlareRunner (no duplicate)")

    conv = (JAVA / "OceanAgentConversation.java").read_text(encoding="utf-8")
    assert_true("withExtraTools" in conv, "OceanAgentConversation injects dynamic ToolMesh declarations")
    assert_true("Ocean-Flare" in conv and "VisualLoop" in conv and "RoStudio" in conv, "OceanAgentConversation embeds ecosystem guidance")

    manifest = (ROOT / "android/app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert_true(".agents.AgentControlCenterActivity" in manifest, "AgentControlCenterActivity registered in manifest")
    assert_true("io.github.rippelz.rustudio.RustudioActivity" in manifest and ':rostudio' in manifest, "RoStudio isolated in :rostudio process")


def write_offline_org_json(tmp: pathlib.Path):
    oj = tmp / "org/json"
    oj.mkdir(parents=True, exist_ok=True)
    (oj / "JSONArray.java").write_text(r'''
package org.json;
import java.util.*;
public class JSONArray {
    final List<Object> items = new ArrayList<>();
    public JSONArray() {}
    public JSONArray(Collection<?> c) { if (c != null) items.addAll(c); }
    public JSONArray(String s) { items.addAll(JSONObject.parseArray(s).items); }
    public int length() { return items.size(); }
    public Object opt(int i) { return (i >= 0 && i < items.size()) ? items.get(i) : null; }
    public JSONObject optJSONObject(int i) { Object v = opt(i); return v instanceof JSONObject ? (JSONObject) v : null; }
    public JSONObject getJSONObject(int i) { return (JSONObject) items.get(i); }
    public String optString(int i, String d) { Object v = opt(i); return v == null ? d : String.valueOf(v); }
    public String getString(int i) { return String.valueOf(items.get(i)); }
    public JSONArray put(Object v) { items.add(v); return this; }
    public JSONArray put(int i, Object v) { items.set(i, v); return this; }
    public Object remove(int i) { return items.remove(i); }
    public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(JSONObject.encode(items.get(i)));
        }
        return sb.append("]").toString();
    }
}
''', encoding="utf-8")
    (oj / "JSONObject.java").write_text(r'''
package org.json;
import java.util.*;
public class JSONObject {
    final Map<String, Object> map = new LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(Map<?, ?> m) { if (m != null) for (Map.Entry<?, ?> e : m.entrySet()) map.put(String.valueOf(e.getKey()), e.getValue()); }
    public JSONObject(String s) { map.putAll(parseObject(s).map); }
    public JSONObject put(String k, Object v) { map.put(k, v); return this; }
    public JSONObject put(String k, int v) { map.put(k, v); return this; }
    public JSONObject put(String k, long v) { map.put(k, v); return this; }
    public JSONObject put(String k, boolean v) { map.put(k, v); return this; }
    public boolean has(String k) { return map.containsKey(k); }
    public Object opt(String k) { return map.get(k); }
    public String optString(String k) { return optString(k, ""); }
    public String optString(String k, String d) { Object v = map.get(k); return v == null ? d : String.valueOf(v); }
    public String getString(String k) { return optString(k, ""); }
    public boolean optBoolean(String k, boolean d) { Object v = map.get(k); return v instanceof Boolean ? (Boolean) v : d; }
    public int optInt(String k, int d) { Object v = map.get(k); return v instanceof Number ? ((Number) v).intValue() : d; }
    public long optLong(String k, long d) { Object v = map.get(k); return v instanceof Number ? ((Number) v).longValue() : d; }
    public JSONObject optJSONObject(String k) { Object v = map.get(k); return v instanceof JSONObject ? (JSONObject) v : null; }
    public JSONArray optJSONArray(String k) { Object v = map.get(k); return v instanceof JSONArray ? (JSONArray) v : null; }
    public JSONArray getJSONArray(String k) { return (JSONArray) map.get(k); }
    public String toString(int indent) { return toString(); }
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        int i = 0;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (i++ > 0) sb.append(",");
            sb.append(encode(e.getKey())).append(":").append(encode(e.getValue()));
        }
        return sb.append("}").toString();
    }
    static String encode(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number || v instanceof JSONObject || v instanceof JSONArray) return v.toString();
        String s = String.valueOf(v);
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else sb.append(c);
        }
        return sb.append("\"").toString();
    }
    static final class Parser {
        final String s; int i = 0;
        Parser(String s) { this.s = s == null ? "{}" : s; }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        Object value() {
            ws();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            if (c == '{') return obj();
            if (c == '[') return arr();
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int st = i;
            while (i < s.length() && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String num = s.substring(st, i);
            return num.contains(".") ? (Object) Double.parseDouble(num) : (Object) Long.parseLong(num);
        }
        String str() {
            i++; StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') break;
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    if (e == 'n') sb.append('\n'); else if (e == 'r') sb.append('\r');
                    else if (e == 't') sb.append('\t'); else sb.append(e);
                } else sb.append(c);
            }
            return sb.toString();
        }
        JSONObject obj() {
            JSONObject o = new JSONObject(); i++; ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return o; }
            while (i < s.length()) {
                ws(); String k = str(); ws(); i++; // skip ':'
                o.map.put(k, value()); ws();
                char c = s.charAt(i++);
                if (c == '}') break;
            }
            return o;
        }
        JSONArray arr() {
            JSONArray a = new JSONArray(); i++; ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (i < s.length()) {
                a.items.add(value()); ws();
                char c = s.charAt(i++);
                if (c == ']') break;
            }
            return a;
        }
    }
    static JSONObject parseObject(String s) { return new Parser(s).obj(); }
    static JSONArray parseArray(String s) { return new Parser(s).arr(); }
}
''', encoding="utf-8")
    return [str(oj / "JSONArray.java"), str(oj / "JSONObject.java")]


def test_live_jvm():
    print("=== 2. Live JVM Orchestration, Permissions, DAG, Concurrency, Events ===")
    with tempfile.TemporaryDirectory() as td:
        tmp = pathlib.Path(td)
        src_files = write_offline_org_json(tmp)
        # Lightweight androidx.annotation stubs so pure JVM compiles Android-annotated Java cleanly
        ann = tmp / "androidx/annotation"
        ann.mkdir(parents=True)
        (ann / "NonNull.java").write_text("package androidx.annotation; public @interface NonNull {}")
        (ann / "Nullable.java").write_text("package androidx.annotation; public @interface Nullable {}")

        # Minimal android.content.Context stub only for class loading of AgentMeshStore/OceanMemoryStore
        actx = tmp / "android/content"
        actx.mkdir(parents=True)
        (actx / "Context.java").write_text(
            "package android.content; import java.io.File; public class Context { public Context getApplicationContext(){return this;} public File getFilesDir(){return null;} }"
        )

        # Copy target pure-Java production classes verbatim
        targets = [
            "core/OceanEventBus.java",
            "agents/AgentProfile.java",
            "agents/AgentMeshStore.java",
            "agents/AgentMeshOrchestrator.java",
        ]
        src_files += [
            str(ann / "NonNull.java"),
            str(ann / "Nullable.java"),
            str(actx / "Context.java"),
        ]
        for rel in targets:
            dst = tmp / "studio/ocean/app" / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_text((JAVA / rel).read_text(encoding="utf-8"), encoding="utf-8")
            src_files.append(str(dst))

        harness = tmp / "OrchestrationTest.java"
        harness.write_text(r'''
import java.io.File;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.json.*;
import studio.ocean.app.agents.*;
import studio.ocean.app.core.OceanEventBus;

public class OrchestrationTest {
    static void ok(boolean c, String m) {
        if (!c) throw new AssertionError("FAIL: " + m);
        System.out.println("  PASS: " + m);
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        AtomicInteger events = new AtomicInteger();
        OceanEventBus.Listener lst = (topic, id, ts) -> events.incrementAndGet();
        OceanEventBus.get().subscribeAll(lst);

        // 1. AgentMeshStore persistence + up to 3 Lead Models
        File meshFile = new File(dir, "mesh.json");
        AgentMeshStore store = new AgentMeshStore(meshFile);
        AgentMeshStore.Settings s = store.getSettings();
        ok(!s.subAgentsEnabled && "single".equals(s.executionMode), "Defaults to single-agent, sub-agents OFF");
        s.leadAgentIds = new ArrayList<>(Arrays.asList("lead", "3d-specialist", "vfx-specialist", "roblox-dev"));
        store.saveSettings(s);
        AgentMeshStore reloaded = new AgentMeshStore(meshFile);
        ok(reloaded.getSettings().leadAgentIds.size() == 3, "Caps leadAgentIds strictly at 3");
        ok(events.get() > 0, "OceanEventBus fired real-time event on saveSettings");

        // 2. Per-agent tool permissions
        AgentProfile ro = reloaded.findAgent("research-specialist");
        ok(!ro.isToolAllowedByProfile("flare_bake_mesh", true), "read_only blocks mutating tools");
        ok(ro.isToolAllowedByProfile("library_search", false), "read_only permits read-only tools");
        AgentProfile vfx = reloaded.findAgent("vfx-specialist");
        ok(!vfx.isToolAllowedByProfile("terminal_pkg_install", true), "explicit deniedTools blocks install");
        reloaded.setToolPermission("vfx-specialist", "flare_bake_texture", false);
        ok(!reloaded.findAgent("vfx-specialist").isToolAllowedByProfile("flare_bake_texture", true), "revoked tool denied immediately");

        // 3. Single-agent mode refuses multi-task delegation
        AgentMeshOrchestrator singleOrch = new AgentMeshOrchestrator(reloaded.getSettings(), reloaded.listAgents());
        boolean refused = false;
        try {
            singleOrch.executeGraph(Arrays.asList(
                new AgentMeshOrchestrator.TaskNode("t1", "3d-specialist", "mesh", Collections.emptyList(), 1),
                new AgentMeshOrchestrator.TaskNode("t2", "vfx-specialist", "vfx", Collections.emptyList(), 1)
            ), (a, n, d, c) -> "ok", null, 10);
        } catch (IllegalStateException e) { refused = true; }
        ok(refused, "Single-agent / disabled sub-agents refuses multi-task delegation");

        // 4. Multi-agent parallel DAG + sequential dependency + concurrency limit
        AgentMeshStore.Settings ms = reloaded.getSettings();
        ms.subAgentsEnabled = true;
        ms.executionMode = AgentMeshStore.MODE_MULTI;
        ms.maxConcurrentAgents = 2;
        ms.maxActiveSubAgents = 4;
        ms.maxDelegationDepth = 2;
        ms.taskBudgetMaxToolCalls = 2;
        reloaded.saveSettings(ms);

        AgentMeshOrchestrator orch = new AgentMeshOrchestrator(ms, reloaded.listAgents());
        AtomicInteger cur = new AtomicInteger(0);
        AtomicInteger peak = new AtomicInteger(0);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        JSONObject snap = orch.executeGraph(Arrays.asList(
            new AgentMeshOrchestrator.TaskNode("mesh", "3d-specialist", "build dragon mesh", Collections.emptyList(), 1),
            new AgentMeshOrchestrator.TaskNode("tex", "vfx-specialist", "bake slash texture", Collections.emptyList(), 1),
            new AgentMeshOrchestrator.TaskNode("extra", "research-specialist", "check docs", Collections.emptyList(), 1),
            new AgentMeshOrchestrator.TaskNode("integrate", "roblox-dev", "wire into RoStudio", Arrays.asList("mesh", "tex"), 1)
        ), (a, n, deps, c) -> {
            int now = cur.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try { Thread.sleep(80); } finally { cur.decrementAndGet(); }
            order.add(n.id);
            if ("integrate".equals(n.id)) {
                ok(deps.containsKey("mesh") && deps.containsKey("tex"), "Dependent task received upstream outputs");
            }
            return a.id + ":done:" + n.id;
        }, null, 10);
        ok(peak.get() <= 2, "Concurrency semaphore enforced peak=" + peak.get() + " <= 2");
        ok(order.indexOf("integrate") > order.indexOf("mesh") && order.indexOf("integrate") > order.indexOf("tex"),
           "Sequential dependency ran strictly after mesh & tex");
        ok(snap.getJSONArray("tasks").length() == 4, "Task graph snapshot records all 4 nodes");

        // 5. Tool call budget enforcement
        ok(orch.tryConsumeToolBudget() && orch.tryConsumeToolBudget() && !orch.tryConsumeToolBudget(),
           "Tool-call budget stops runaway execution at limit=2");

        // 6. Cycle detection
        boolean cycled = false;
        try {
            new AgentMeshOrchestrator(ms, reloaded.listAgents()).executeGraph(Arrays.asList(
                new AgentMeshOrchestrator.TaskNode("a", "3d-specialist", "a", Collections.singletonList("b"), 1),
                new AgentMeshOrchestrator.TaskNode("b", "vfx-specialist", "b", Collections.singletonList("a"), 1)
            ), (a, n, d, c) -> "x", null, 5);
        } catch (IllegalArgumentException e) { cycled = true; }
        ok(cycled, "Cyclic dependency rejected before execution");

        // 7. Disabled agent refused cleanly
        AgentProfile d3 = reloaded.findAgent("3d-specialist");
        d3.enabled = false;
        reloaded.upsertAgent(d3);
        JSONObject disSnap = new AgentMeshOrchestrator(ms, reloaded.listAgents()).executeGraph(Arrays.asList(
            new AgentMeshOrchestrator.TaskNode("t1", "3d-specialist", "should fail", Collections.emptyList(), 1)
        ), (a, n, d, c) -> "should not run", null, 5);
        ok("failed".equals(disSnap.getJSONArray("tasks").getJSONObject(0).getString("status")),
           "Disabled agent task fails honestly without running");

        // 8. Stop-agent / cancel
        AgentMeshOrchestrator stopOrch = new AgentMeshOrchestrator(ms, reloaded.listAgents());
        stopOrch.stopAgent("vfx-specialist");
        JSONObject stopSnap = stopOrch.executeGraph(Arrays.asList(
            new AgentMeshOrchestrator.TaskNode("s1", "vfx-specialist", "stopped", Collections.emptyList(), 1)
        ), (a, n, d, c) -> "should not run", null, 5);
        ok("cancelled".equals(stopSnap.getJSONArray("tasks").getJSONObject(0).getString("status")),
           "Stopped agent task cancelled honestly");

        // 9. Custom agent creation + delete
        AgentProfile custom = reloaded.createCustomAgent("Audio Pro", "Roblox SFX", "Make clean impact SFX");
        ok(reloaded.findAgent(custom.id) != null, "Custom agent persisted");
        ok(reloaded.deleteAgent(custom.id) && reloaded.findAgent(custom.id) == null, "Custom agent removed");
        ok(!reloaded.deleteAgent("lead"), "Primary lead protected from accidental deletion");
    }
}
''')
        src_files.append(str(harness))
        classes = tmp / "classes"
        classes.mkdir()
        subprocess.run(["javac", "-d", str(classes)] + src_files, check=True)
        subprocess.run(["java", "-cp", str(classes), "OrchestrationTest", str(tmp)], check=True)


if __name__ == "__main__":
    test_static_contracts()
    test_live_jvm()
    print("=== ALL UNIFIED ORCHESTRATION TESTS PASSED ===")
