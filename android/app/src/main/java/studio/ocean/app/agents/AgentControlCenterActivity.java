package studio.ocean.app.agents;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import studio.ocean.app.OceanModal;
import studio.ocean.app.R;
import studio.ocean.app.core.OceanEventBus;
import studio.ocean.app.core.OceanMemoryStore;
import studio.ocean.app.core.OceanToolMesh;
import studio.ocean.app.mcp.McpClientManager;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ModelDescriptor;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.router.SmartRouter;
import studio.ocean.app.providers.state.ProviderConnectionStore;

/**
 * User-controlled Agent Control Center for Ocean's AgentMesh, OmniRoute, ToolMesh, and Ocean Memory.
 * Every toggle and limit directly governs live execution in OceanAgentRunner & AgentMeshOrchestrator.
 */
public final class AgentControlCenterActivity extends AppCompatActivity {
    private static volatile AgentMeshOrchestrator ACTIVE_ORCHESTRATOR;

    public static void setActiveOrchestrator(AgentMeshOrchestrator orch) {
        ACTIVE_ORCHESTRATOR = orch;
    }

    public static AgentMeshOrchestrator getActiveOrchestrator() {
        return ACTIVE_ORCHESTRATOR;
    }

    private LinearLayout content;
    private AgentMeshStore store;
    private OceanMemoryStore memory;
    private final OceanEventBus.Listener busListener = (topic, id, ts) -> runOnUiThread(this::render);

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = AgentMeshStore.getInstance(this);
        memory = OceanMemoryStore.getInstance(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.ocean_background));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(10), dp(12), dp(10));
        Button back = secBtn("←");
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(40)));
        TextView title = new TextView(this);
        title.setText("Agent Control Center");
        title.setTextSize(17f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(getColor(R.color.ocean_ink));
        title.setPadding(dp(10), 0, 0, 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button addAgent = priBtn("+ Agent");
        addAgent.setOnClickListener(v -> showCreateAgentDialog());
        bar.addView(addAgent, new LinearLayout.LayoutParams(-2, dp(38)));
        root.addView(bar);

        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(14), dp(4), dp(14), dp(28));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        OceanEventBus.get().subscribeAll(busListener);
        render();
    }

    @Override protected void onPause() {
        OceanEventBus.get().unsubscribe(busListener);
        super.onPause();
    }

    private void render() {
        if (content == null) return;
        content.removeAllViews();
        AgentMeshStore.Settings s = store.getSettings();

        // 1. Live Orchestration Controls
        LinearLayout orchCard = card();
        orchCard.addView(sectionTitle("ORCHESTRATION BOUNDARIES"));
        orchCard.addView(muted("All switches immediately govern Lead Agent execution, delegation, and routing."));
        orchCard.addView(toggleRow("Enable Sub-Agents", "Allow Lead Agent to delegate subtasks", s.subAgentsEnabled, checked -> {
            AgentMeshStore.Settings n = store.getSettings();
            n.subAgentsEnabled = checked;
            if (!checked) n.executionMode = AgentMeshStore.MODE_SINGLE;
            store.saveSettings(n);
        }));
        orchCard.addView(modeRow("Execution Mode",
                AgentMeshStore.MODE_MULTI.equals(s.executionMode) ? "Multi-Agent" : "Single-Agent",
                () -> {
                    AgentMeshStore.Settings n = store.getSettings();
                    if (AgentMeshStore.MODE_SINGLE.equals(n.executionMode)) {
                        n.executionMode = AgentMeshStore.MODE_MULTI;
                        n.subAgentsEnabled = true;
                    } else {
                        n.executionMode = AgentMeshStore.MODE_SINGLE;
                    }
                    store.saveSettings(n);
                }));
        orchCard.addView(modeRow("Assignment",
                AgentMeshStore.ASSIGN_MANUAL.equals(s.assignmentMode) ? "Manual" : "Automatic",
                () -> {
                    AgentMeshStore.Settings n = store.getSettings();
                    n.assignmentMode = AgentMeshStore.ASSIGN_AUTO.equals(n.assignmentMode)
                            ? AgentMeshStore.ASSIGN_MANUAL : AgentMeshStore.ASSIGN_AUTO;
                    store.saveSettings(n);
                }));
        orchCard.addView(toggleRow("Allow Route Fallback", "Switch model only if pinned provider fails", s.allowRouteFallback, checked -> {
            AgentMeshStore.Settings n = store.getSettings();
            n.allowRouteFallback = checked;
            store.saveSettings(n);
        }));
        orchCard.addView(toggleRow("Allow Further Delegation", "Let sub-agents delegate to other agents", s.allowFurtherDelegation, checked -> {
            AgentMeshStore.Settings n = store.getSettings();
            n.allowFurtherDelegation = checked;
            store.saveSettings(n);
        }));
        orchCard.addView(stepperRow("Max Active Sub-Agents", s.maxActiveSubAgents, 1, 6, val -> {
            AgentMeshStore.Settings n = store.getSettings(); n.maxActiveSubAgents = val; store.saveSettings(n);
        }));
        orchCard.addView(stepperRow("Max Concurrency", s.maxConcurrentAgents, 1, 4, val -> {
            AgentMeshStore.Settings n = store.getSettings(); n.maxConcurrentAgents = val; store.saveSettings(n);
        }));
        orchCard.addView(stepperRow("Max Delegation Depth", s.maxDelegationDepth, 0, 3, val -> {
            AgentMeshStore.Settings n = store.getSettings(); n.maxDelegationDepth = val; store.saveSettings(n);
        }));
        orchCard.addView(stepperRow("Tool Call Budget", s.taskBudgetMaxToolCalls, 4, 64, val -> {
            AgentMeshStore.Settings n = store.getSettings(); n.taskBudgetMaxToolCalls = val; store.saveSettings(n);
        }));

        AgentMeshOrchestrator live = ACTIVE_ORCHESTRATOR;
        if (live != null) {
            LinearLayout ctrl = new LinearLayout(this);
            ctrl.setPadding(0, dp(8), 0, 0);
            Button pause = secBtn("Pause Run");
            pause.setOnClickListener(v -> { live.pause(); Toast.makeText(this, "Paused active run", Toast.LENGTH_SHORT).show(); });
            Button resume = secBtn("Resume");
            resume.setOnClickListener(v -> { live.resume(); Toast.makeText(this, "Resumed run", Toast.LENGTH_SHORT).show(); });
            Button stop = secBtn("Stop All");
            stop.setTextColor(0xFFB3261E);
            stop.setOnClickListener(v -> { live.cancel(); Toast.makeText(this, "Cancellation requested", Toast.LENGTH_SHORT).show(); });
            ctrl.addView(pause, new LinearLayout.LayoutParams(0, dp(36), 1));
            ctrl.addView(spacer(6));
            ctrl.addView(resume, new LinearLayout.LayoutParams(0, dp(36), 1));
            ctrl.addView(spacer(6));
            ctrl.addView(stop, new LinearLayout.LayoutParams(0, dp(36), 1));
            orchCard.addView(ctrl);
        }
        content.addView(orchCard);

        // 2. Agent Profiles
        TextView agentsHdr = sectionTitle("AGENT PROFILES (" + store.listAgents().size() + ")");
        agentsHdr.setPadding(dp(2), dp(12), 0, dp(6));
        content.addView(agentsHdr);
        for (AgentProfile p : store.listAgents()) {
            int leadIdx = s.leadAgentIds.indexOf(p.id);
            boolean isLead = leadIdx >= 0;
            LinearLayout c = card();
            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView nm = new TextView(this);
            nm.setText(p.displayName + (isLead ? "  ★ LEAD #" + (leadIdx + 1) : ""));
            nm.setTextSize(14.5f);
            nm.setTypeface(null, Typeface.BOLD);
            nm.setTextColor(getColor(R.color.ocean_ink));
            String route = TextUtils.isEmpty(p.providerId) ? "Follow Lead / Auto" : (p.providerId + (TextUtils.isEmpty(p.model) ? "" : " · " + p.model));
            TextView meta = muted(p.role + " · " + p.permissionLevel + " · " + route + "\nStatus: " + p.status
                    + (TextUtils.isEmpty(p.currentTask) ? "" : " — " + p.currentTask));
            info.addView(nm);
            info.addView(meta);
            top.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
            SwitchCompat sw = new SwitchCompat(this);
            sw.setChecked(p.enabled);
            sw.setOnCheckedChangeListener((b, ch) -> {
                p.enabled = ch;
                store.upsertAgent(p);
            });
            top.addView(sw);
            c.addView(top);

            LinearLayout btns = new LinearLayout(this);
            btns.setPadding(0, dp(8), 0, 0);
            Button editBtn = secBtn("Edit");
            editBtn.setOnClickListener(v -> showEditAgentDialog(p));
            Button toolsBtn = secBtn("Tools");
            toolsBtn.setOnClickListener(v -> showAgentToolsDialog(p));
            btns.addView(editBtn, new LinearLayout.LayoutParams(0, dp(36), 1));
            btns.addView(spacer(6));
            btns.addView(toolsBtn, new LinearLayout.LayoutParams(0, dp(36), 1));
            Button leadBtn = secBtn(isLead ? "★ Lead #" + (leadIdx + 1) : "+ Lead");
            leadBtn.setOnClickListener(v -> {
                AgentMeshStore.Settings n = store.getSettings();
                if (n.leadAgentIds.contains(p.id)) {
                    if (n.leadAgentIds.size() <= 1) {
                        Toast.makeText(this, "Keep at least 1 Lead Model selected", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    n.leadAgentIds.remove(p.id);
                } else {
                    if (n.leadAgentIds.size() >= 3) {
                        Toast.makeText(this, "Maximum 3 Lead Models allowed — tap an active Lead to swap", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    n.leadAgentIds.add(p.id);
                    p.enabled = true;
                    store.upsertAgent(p);
                }
                n.leadAgentId = n.leadAgentIds.get(0);
                store.saveSettings(n);
            });
            btns.addView(spacer(6));
            btns.addView(leadBtn, new LinearLayout.LayoutParams(0, dp(36), 1.05f));
            if (!"lead".equals(p.id)) {
                Button delBtn = secBtn("Remove");
                delBtn.setTextColor(0xFFB3261E);
                delBtn.setOnClickListener(v -> store.deleteAgent(p.id));
                btns.addView(spacer(6));
                btns.addView(delBtn, new LinearLayout.LayoutParams(0, dp(36), 0.9f));
            }
            c.addView(btns);
            content.addView(c);
        }

        // 3. Global ToolMesh Permissions
        TextView tmHdr = sectionTitle("GLOBAL TOOLMESH PERMISSIONS");
        tmHdr.setPadding(dp(2), dp(12), 0, dp(6));
        content.addView(tmHdr);
        LinearLayout tmCard = card();
        List<OceanToolMesh.ToolSpec> specs = OceanToolMesh.catalog(this, McpClientManager.getInstance(this));
        tmCard.addView(muted(specs.size() + " real tools registered across Flare, Library, Viewport, Terminal, RoStudio, Roblox, Memory & MCP."));
        for (OceanToolMesh.ToolSpec spec : specs) {
            boolean allowed = OceanToolMesh.isGloballyAllowed(this, spec.id);
            tmCard.addView(toggleRow(spec.name + " [" + spec.category + "]",
                    spec.module + " · " + spec.healthNote + (spec.mutating ? " · mutating" : " · read-only"),
                    allowed,
                    checked -> OceanToolMesh.setGloballyAllowed(this, spec.id, checked)));
        }
        content.addView(tmCard);

        // 4. Ocean Memory & Task Graph Inspector
        TextView memHdr = sectionTitle("OCEAN MEMORY & TASK GRAPH");
        memHdr.setPadding(dp(2), dp(12), 0, dp(6));
        content.addView(memHdr);
        LinearLayout memCard = card();
        JSONObject sum = memory.summary(null);
        memCard.addView(muted("Active Project: " + sum.optString("name", "Default")
                + " (" + sum.optString("projectId", "default") + ")"
                + "\nAssets linked: " + sum.optInt("assetRefCount")
                + " · Decisions: " + (sum.optJSONArray("decisions") == null ? 0 : sum.optJSONArray("decisions").length())
                + " · VisualLoop checks: " + sum.optInt("iterationCount")
                + " · Tool runs: " + sum.optInt("toolLogCount")));
        Button projBtn = secBtn("Switch / New Project");
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(-1, dp(38));
        pbLp.topMargin = dp(8);
        projBtn.setOnClickListener(v -> showProjectSwitcher());
        memCard.addView(projBtn, pbLp);

        JSONArray graphs = memory.recentTaskGraphs(null, 3);
        if (graphs.length() > 0) {
            memCard.addView(sectionTitle("RECENT TASK GRAPHS"));
            for (int i = 0; i < graphs.length(); i++) {
                JSONObject g = graphs.optJSONObject(i);
                if (g == null) continue;
                StringBuilder sb = new StringBuilder();
                sb.append(g.optString("runId")).append(" · ").append(g.optString("mode"))
                        .append(" · tools ").append(g.optInt("toolCallsUsed")).append("/").append(g.optInt("toolBudget"));
                JSONArray tasks = g.optJSONArray("tasks");
                if (tasks != null) {
                    for (int t = 0; t < tasks.length(); t++) {
                        JSONObject tk = tasks.optJSONObject(t);
                        if (tk == null) continue;
                        sb.append("\n  [").append(tk.optString("status")).append("] ")
                                .append(tk.optString("agentId")).append(": ")
                                .append(tk.optString("description"));
                        if (!tk.optString("error").isEmpty()) sb.append(" (ERR: ").append(tk.optString("error")).append(")");
                    }
                }
                TextView tv = muted(sb.toString());
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextSize(10.5f);
                tv.setPadding(0, dp(4), 0, dp(4));
                memCard.addView(tv);
            }
        }
        JSONArray logs = memory.recentToolLog(null, 10);
        if (logs.length() > 0) {
            memCard.addView(sectionTitle("RECENT TOOL EXECUTION LOG"));
            for (int i = 0; i < logs.length(); i++) {
                JSONObject l = logs.optJSONObject(i);
                if (l == null) continue;
                TextView tv = muted((l.optBoolean("denied") ? "DENY" : (l.optBoolean("ok") ? "OK" : "FAIL"))
                        + " · " + l.optString("agentId") + " → " + l.optString("toolId")
                        + " (" + l.optInt("durationMs") + "ms): " + l.optString("summary"));
                tv.setTypeface(Typeface.MONOSPACE);
                tv.setTextSize(10.5f);
                memCard.addView(tv);
            }
        }
        content.addView(memCard);
    }

    private void showCreateAgentDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText nameIn = fieldInput("Display name (e.g. Audio Designer)");
        EditText roleIn = fieldInput("Role (e.g. Roblox SFX & Music)");
        EditText instIn = fieldInput("Instructions & responsibilities");
        form.addView(nameIn); form.addView(roleIn); form.addView(instIn);
        OceanModal.create(this)
                .setTitle("Create Custom Agent")
                .setCustomView(form)
                .setPositiveButton("Create", v -> {
                    String n = nameIn.getText().toString().trim();
                    if (n.isEmpty()) { Toast.makeText(this, "Name required", Toast.LENGTH_SHORT).show(); return; }
                    store.createCustomAgent(n, roleIn.getText().toString(), instIn.getText().toString());
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showEditAgentDialog(AgentProfile p) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText nameIn = fieldInput("Display name"); nameIn.setText(p.displayName);
        EditText roleIn = fieldInput("Role"); roleIn.setText(p.role);
        EditText instIn = fieldInput("Instructions"); instIn.setText(p.instructions);
        form.addView(nameIn); form.addView(roleIn); form.addView(instIn);

        final String[] selPerm = {p.permissionLevel};
        Button permBtn = secBtn("Permission Level: " + selPerm[0]);
        permBtn.setOnClickListener(v -> {
            if (AgentProfile.PERM_READ_ONLY.equals(selPerm[0])) selPerm[0] = AgentProfile.PERM_WORKSPACE;
            else if (AgentProfile.PERM_WORKSPACE.equals(selPerm[0])) selPerm[0] = AgentProfile.PERM_FULL;
            else selPerm[0] = AgentProfile.PERM_READ_ONLY;
            permBtn.setText("Permission Level: " + selPerm[0]);
        });
        form.addView(permBtn);

        final String[] selProv = {p.providerId == null ? "" : p.providerId};
        final String[] selModel = {p.model == null ? "" : p.model};
        TextView modelLbl = muted("Model route: " + (selProv[0].isEmpty() ? "Follow Lead / Auto" : selProv[0] + " · " + selModel[0]));
        form.addView(modelLbl);
        Button clearModel = secBtn("Use Lead / Auto Model");
        clearModel.setOnClickListener(v -> { selProv[0] = ""; selModel[0] = ""; modelLbl.setText("Model route: Follow Lead / Auto"); });
        form.addView(clearModel);
        for (ProviderConnection c : new ProviderConnectionStore(this).listAll()) {
            if (c.status != ConnectionStatus.CONNECTED || !SmartRouter.isChatCapable(c)) continue;
            String m = TextUtils.isEmpty(c.selectedModel) ? "default" : c.selectedModel;
            Button b = secBtn(c.providerId + " · " + m);
            b.setOnClickListener(v -> { selProv[0] = c.providerId; selModel[0] = m; modelLbl.setText("Model route: " + selProv[0] + " · " + selModel[0]); });
            form.addView(b);
            if (c.models != null) {
                int extra = 0;
                for (ModelDescriptor md : c.models) {
                    if (md == null || TextUtils.isEmpty(md.id) || md.id.equals(m) || ++extra > 2) continue;
                    Button mb = secBtn("  ↳ " + md.id);
                    mb.setOnClickListener(v -> { selProv[0] = c.providerId; selModel[0] = md.id; modelLbl.setText("Model route: " + selProv[0] + " · " + selModel[0]); });
                    form.addView(mb);
                }
            }
        }

        OceanModal.create(this)
                .setTitle("Edit " + p.displayName)
                .setCustomView(form)
                .setPositiveButton("Save", v -> {
                    p.displayName = nameIn.getText().toString().trim().isEmpty() ? p.displayName : nameIn.getText().toString().trim();
                    p.role = roleIn.getText().toString().trim();
                    p.instructions = instIn.getText().toString().trim();
                    p.permissionLevel = selPerm[0];
                    p.providerId = selProv[0];
                    p.model = selModel[0];
                    store.upsertAgent(p);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showAgentToolsDialog(AgentProfile p) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(muted("Per-agent tool overrides. Global ToolMesh blocks and read_only role always apply."));
        for (OceanToolMesh.ToolSpec spec : OceanToolMesh.catalog(this, McpClientManager.getInstance(this))) {
            boolean allowed = OceanToolMesh.isPermitted(this, p, spec.id, spec.mutating);
            form.addView(toggleRow(spec.name, spec.category + " · " + (spec.mutating ? "mutating" : "read-only"),
                    allowed, checked -> store.setToolPermission(p.id, spec.id, checked)));
        }
        OceanModal.create(this)
                .setTitle("Tools · " + p.displayName)
                .setCustomView(form)
                .setNegativeButton("Done", null)
                .show();
    }

    private void showProjectSwitcher() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        for (JSONObject p : memory.listProjects()) {
            String id = p.optString("id");
            Button b = secBtn(p.optString("name", id) + " (" + p.optInt("assetRefs") + " assets)");
            b.setOnClickListener(v -> {
                memory.setActiveProject(id, p.optString("name", id));
                render();
            });
            form.addView(b);
        }
        EditText newIn = fieldInput("New project name");
        form.addView(newIn);
        OceanModal.create(this)
                .setTitle("Ocean Memory Projects")
                .setExplanation("Switch project context or create a new isolated project boundary.")
                .setCustomView(form)
                .setPositiveButton("Create & Switch", v -> {
                    String name = newIn.getText().toString().trim();
                    if (!name.isEmpty()) {
                        memory.setActiveProject(name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_-]+", "_"), name);
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable d = new GradientDrawable();
        d.setColor(getColor(R.color.ocean_surface));
        d.setCornerRadius(dp(12));
        d.setStroke(dp(1), getColor(R.color.ocean_border));
        c.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(8);
        c.setLayoutParams(lp);
        return c;
    }

    private View toggleRow(String title, String sub, boolean checked, java.util.function.Consumer<Boolean> onChange) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(6), 0, dp(6));
        LinearLayout tx = new LinearLayout(this);
        tx.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title); t.setTextSize(13f); t.setTextColor(getColor(R.color.ocean_ink));
        tx.addView(t);
        tx.addView(muted(sub));
        r.addView(tx, new LinearLayout.LayoutParams(0, -2, 1));
        SwitchCompat sw = new SwitchCompat(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, ch) -> onChange.accept(ch));
        r.addView(sw);
        return r;
    }

    private View modeRow(String label, String value, Runnable onToggle) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(5), 0, dp(5));
        TextView t = new TextView(this);
        t.setText(label); t.setTextSize(13f); t.setTextColor(getColor(R.color.ocean_ink));
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        Button b = secBtn(value + " ⇄");
        b.setOnClickListener(v -> onToggle.run());
        r.addView(b, new LinearLayout.LayoutParams(-2, dp(34)));
        return r;
    }

    private View stepperRow(String label, int val, int min, int max, java.util.function.IntConsumer onSet) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(4), 0, dp(4));
        TextView t = new TextView(this);
        t.setText(label); t.setTextSize(13f); t.setTextColor(getColor(R.color.ocean_ink));
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        Button minus = secBtn("−");
        minus.setOnClickListener(v -> { if (val > min) onSet.accept(val - 1); });
        TextView num = new TextView(this);
        num.setText(String.valueOf(val)); num.setTextSize(13.5f); num.setGravity(Gravity.CENTER);
        num.setTypeface(null, Typeface.BOLD); num.setTextColor(getColor(R.color.ocean_ink));
        Button plus = secBtn("+");
        plus.setOnClickListener(v -> { if (val < max) onSet.accept(val + 1); });
        r.addView(minus, new LinearLayout.LayoutParams(dp(38), dp(34)));
        r.addView(num, new LinearLayout.LayoutParams(dp(36), dp(34)));
        r.addView(plus, new LinearLayout.LayoutParams(dp(38), dp(34)));
        return r;
    }

    private EditText fieldInput(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(13f);
        e.setTextColor(getColor(R.color.ocean_ink));
        e.setBackgroundResource(R.drawable.auth_field_background);
        e.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(8);
        e.setLayoutParams(lp);
        return e;
    }

    private TextView sectionTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(11f); t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(getColor(R.color.ocean_muted));
        t.setPadding(0, dp(4), 0, dp(4));
        return t;
    }

    private TextView muted(String s) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(11.5f); t.setTextColor(getColor(R.color.ocean_muted));
        return t;
    }

    private Button priBtn(String text) {
        Button b = new Button(this);
        b.setText(text); b.setAllCaps(false); b.setTextSize(12f);
        b.setTextColor(getColor(R.color.ocean_background));
        b.setBackgroundResource(R.drawable.primary_button_background);
        return b;
    }

    private Button secBtn(String text) {
        Button b = new Button(this);
        b.setText(text); b.setAllCaps(false); b.setTextSize(12f);
        b.setTextColor(getColor(R.color.ocean_ink));
        b.setBackgroundResource(R.drawable.button_secondary);
        return b;
    }

    private View spacer(int dpW) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(dpW), 1));
        return v;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
