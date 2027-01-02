package studio.ocean.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import studio.ocean.app.agents.AgentControlCenterActivity;
import studio.ocean.app.library.OceanLibraryActivity;
import studio.ocean.app.library.OceanLibraryStore;
import studio.ocean.app.mcp.OceanMcpHostActivity;
import studio.ocean.app.models.local.LocalModel;
import studio.ocean.app.models.local.LocalModelManager;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.ProvidersConnectActivity;
import studio.ocean.app.providers.auth.SessionCookieFallback;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ModelDescriptor;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.router.SmartRouter;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ProviderConnectionStore;
import studio.ocean.app.render.OceanViewportActivity;
import studio.ocean.app.rostudio.RoStudioBridge;

/**
 * Full-screen Playground workspace synced live with:
 *  - Connected Roblox account profile & CSRF-aware tool execution
 *  - All connected provider tools & Ocean Flare/MCP capabilities
 *  - Shared Terminal Asset Library (auto-syncs meshes, textures, Luau scripts)
 *  - Real OceanAgentRunner inference over synced providers/models
 */
public final class PlaygroundActivity extends Activity {
    private static final int PICK_ATTACHMENTS = 4201;
    private static final int BLACK = 0xFF000000;
    private static final int PANEL = 0xFF101010;
    private static final int PANEL_2 = 0xFF171717;
    private static final int BORDER = 0xFF303030;
    private static final int WHITE = 0xFFF4F4F4;
    private static final int MUTED = 0xFF929292;
    private static final int MINT = 0xFF2ED4A7;
    private static final int MINT_BG = 0xFF0E2922;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private LinearLayout drawer;
    private View scrim;
    private LinearLayout attachmentStrip;
    private LinearLayout heroView;
    private ScrollView transcriptScroll;
    private LinearLayout transcriptBox;
    private TextView modelButton;
    private TextView robloxChip;
    private TextView drawerRobloxTitle;
    private TextView drawerRobloxSub;
    private TextView drawerToolsSub;
    private TextView drawerAssetsSub;
    private EditText composerInput;
    private OceanAgentRunner agentRunner;
    private final List<Uri> attachments = new ArrayList<>();
    private final List<String> attachedLibraryNames = new ArrayList<>();

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setStatusBarColor(BLACK);
        getWindow().setNavigationBarColor(BLACK);
        if (android.os.Build.VERSION.SDK_INT >= 23) getWindow().getDecorView().setSystemUiVisibility(0);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        }
        agentRunner = new OceanAgentRunner(this);
        build();
        syncWorkspaceAssetsAsync(false);
    }

    private String lastSyncedChatSignature = "";

    @Override protected void onResume() {
        super.onResume();
        refreshSyncedState();
        syncTranscriptFromSharedStore();
        syncWorkspaceAssetsAsync(false);
    }

    private GradientDrawable bg(int color, float radius, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    private TextView text(String value, float size, int color) {
        TextView t = new TextView(this);
        t.setText(value); t.setTextSize(size); t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }

    private TextView pill(String value) {
        TextView t = text(value, 12.5f, WHITE);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), 0, dp(12), 0);
        t.setBackground(bg(PANEL_2, 16, BORDER));
        return t;
    }

    private void build() {
        root = new FrameLayout(this);
        root.setBackgroundColor(BLACK);
        setContentView(root);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BLACK);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        // Top bar
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(12), dp(6), dp(12), dp(4));
        page.addView(top, new LinearLayout.LayoutParams(-1, dp(60)));

        TextView menu = pill("☰");
        menu.setTextSize(19);
        menu.setContentDescription("Open Playground tools");
        menu.setOnClickListener(v -> openDrawer());
        top.addView(menu, new LinearLayout.LayoutParams(dp(44), dp(40)));

        TextView title = text("PLAYGROUND", 11, 0xFF707070);
        title.setLetterSpacing(.16f);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, -2, 1);
        titleLp.leftMargin = dp(10);
        top.addView(title, titleLp);

        robloxChip = pill("Roblox");
        robloxChip.setTextSize(11.5f);
        robloxChip.setOnClickListener(v -> onRobloxChipClicked());
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, dp(36));
        rLp.rightMargin = dp(6);
        top.addView(robloxChip, rLp);

        TextView studio = pill("◇  RoStudio");
        studio.setTextColor(MINT);
        studio.setBackground(bg(MINT_BG, 16, MINT));
        studio.setContentDescription("Open RoStudio");
        studio.setOnClickListener(v -> RoStudioBridge.launch(this, null));
        top.addView(studio, new LinearLayout.LayoutParams(-2, dp(38)));

        FrameLayout body = new FrameLayout(this);
        page.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));

        // Hero (hidden once transcript starts)
        heroView = new LinearLayout(this);
        heroView.setOrientation(LinearLayout.VERTICAL);
        heroView.setGravity(Gravity.CENTER);
        heroView.setPadding(dp(20), 0, dp(20), dp(16));
        body.addView(heroView, new FrameLayout.LayoutParams(-1, -1));

        PlaygroundMark mark = new PlaygroundMark(this);
        heroView.addView(mark, new LinearLayout.LayoutParams(dp(72), dp(72)));

        TextView heading = text("What will you build?", 29, WHITE);
        heading.setGravity(Gravity.CENTER);
        heading.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(-1, -2);
        hLp.topMargin = dp(20);
        heroView.addView(heading, hLp);

        TextView sub = text("Synced with Roblox, Terminal Library & connected tools.", 13.5f, MUTED);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, -2);
        sLp.topMargin = dp(8);
        heroView.addView(sub, sLp);

        LinearLayout prompts = new LinearLayout(this);
        prompts.setGravity(Gravity.CENTER);
        prompts.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(-2, dp(38));
        pLp.topMargin = dp(20);
        heroView.addView(prompts, pLp);
        String[] starters = {"Build a scene", "Run tools", "Bake VFX"};
        for (String s : starters) {
            TextView p = pill(s);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -1);
            lp.leftMargin = dp(5); lp.rightMargin = dp(5);
            prompts.addView(p, lp);
            p.setOnClickListener(v -> {
                if ("Run tools".equals(s)) {
                    showToolsSheet();
                } else if (composerInput != null) {
                    composerInput.setText("Bake VFX".equals(s)
                            ? "Generate a Roblox slash VFX texture and Luau script using Ocean Flare and save to Library."
                            : "Build a 3D Roblox obby scene plan with reusable assets from Library.");
                    composerInput.requestFocus();
                }
            });
        }

        // Live transcript scroll (shown once messages or tool outputs exist)
        transcriptScroll = new ScrollView(this);
        transcriptScroll.setVisibility(View.GONE);
        transcriptBox = new LinearLayout(this);
        transcriptBox.setOrientation(LinearLayout.VERTICAL);
        transcriptBox.setPadding(dp(14), dp(12), dp(14), dp(16));
        transcriptScroll.addView(transcriptBox);
        body.addView(transcriptScroll, new FrameLayout.LayoutParams(-1, -1));

        // Composer
        LinearLayout composerWrap = new LinearLayout(this);
        composerWrap.setOrientation(LinearLayout.VERTICAL);
        composerWrap.setPadding(dp(12), 0, dp(12), dp(10));
        page.addView(composerWrap, new LinearLayout.LayoutParams(-1, -2));

        attachmentStrip = new LinearLayout(this);
        attachmentStrip.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView attachmentScroll = new HorizontalScrollView(this);
        attachmentScroll.setHorizontalScrollBarEnabled(false);
        attachmentScroll.addView(attachmentStrip, new HorizontalScrollView.LayoutParams(-2, dp(36)));
        attachmentScroll.setVisibility(View.GONE);
        attachmentScroll.setId(R.id.playground_attachment_scroll);
        composerWrap.addView(attachmentScroll, new LinearLayout.LayoutParams(-1, dp(36)));

        LinearLayout composer = new LinearLayout(this);
        composer.setOrientation(LinearLayout.VERTICAL);
        composer.setPadding(dp(10), dp(8), dp(10), dp(8));
        composer.setBackground(bg(PANEL, 24, BORDER));
        composerWrap.addView(composer, new LinearLayout.LayoutParams(-1, -2));

        composerInput = new EditText(this);
        composerInput.setId(R.id.playground_input);
        composerInput.setHint("Ask Playground to build or run tools…");
        composerInput.setHintTextColor(0xFF6E6E6E);
        composerInput.setTextColor(WHITE);
        composerInput.setTextSize(15.5f);
        composerInput.setBackgroundColor(0x00000000);
        composerInput.setGravity(Gravity.TOP | Gravity.START);
        composerInput.setMinHeight(dp(50));
        composerInput.setMaxLines(6);
        composerInput.setPadding(dp(8), dp(8), dp(8), dp(8));
        composer.addView(composerInput, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        composer.addView(actions, new LinearLayout.LayoutParams(-1, dp(46)));

        TextView add = pill("+");
        add.setTextSize(21);
        add.setContentDescription("Upload photos, videos, files or 3D assets");
        add.setOnClickListener(v -> chooseFiles());
        actions.addView(add, new LinearLayout.LayoutParams(dp(40), dp(38)));

        TextView store = pill("Assets");
        LinearLayout.LayoutParams storeLp = new LinearLayout.LayoutParams(-2, dp(38));
        storeLp.leftMargin = dp(6);
        actions.addView(store, storeLp);
        store.setOnClickListener(v -> showLibraryAssetsSheet());

        TextView toolsBtn = pill("Tools");
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-2, dp(38));
        tLp.leftMargin = dp(6);
        actions.addView(toolsBtn, tLp);
        toolsBtn.setOnClickListener(v -> showToolsSheet());

        modelButton = pill("Model  ⌄");
        LinearLayout.LayoutParams modelLp = new LinearLayout.LayoutParams(0, dp(38), 1);
        modelLp.leftMargin = dp(6);
        actions.addView(modelButton, modelLp);
        modelButton.setOnClickListener(this::showModels);

        TextView send = pill("↑");
        send.setTextSize(19);
        send.setBackground(bg(WHITE, 19, 0));
        send.setTextColor(BLACK);
        send.setContentDescription("Send");
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        sendLp.leftMargin = dp(6);
        actions.addView(send, sendLp);
        send.setOnClickListener(v -> submitPrompt());

        buildDrawer();
        refreshSyncedState();
    }

    private void buildDrawer() {
        scrim = new View(this);
        scrim.setBackgroundColor(0x99000000);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> closeDrawer());
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

        drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setPadding(dp(18), dp(22), dp(18), dp(18));
        drawer.setBackgroundColor(0xFF0A0A0A);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(292), -1, Gravity.START);
        root.addView(drawer, lp);
        drawer.setTranslationX(-dp(292));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        drawer.addView(head, new LinearLayout.LayoutParams(-1, dp(50)));
        PlaygroundMark mini = new PlaygroundMark(this);
        head.addView(mini, new LinearLayout.LayoutParams(dp(32), dp(32)));
        TextView label = text("Playground", 18, WHITE);
        label.setTypeface(null, Typeface.BOLD);
        label.setPadding(dp(10), 0, 0, 0);
        head.addView(label, new LinearLayout.LayoutParams(0, -1, 1));
        TextView close = pill("×");
        close.setTextSize(20);
        close.setOnClickListener(v -> closeDrawer());
        head.addView(close, new LinearLayout.LayoutParams(dp(38), dp(36)));

        // Synced Roblox Profile card inside Drawer
        LinearLayout robloxCard = new LinearLayout(this);
        robloxCard.setOrientation(LinearLayout.VERTICAL);
        robloxCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        robloxCard.setBackground(bg(PANEL_2, 14, BORDER));
        drawerRobloxTitle = text("Roblox · Not Connected", 13.5f, WHITE);
        drawerRobloxTitle.setTypeface(null, Typeface.BOLD);
        drawerRobloxSub = text("Tap to connect via Providers", 11f, MUTED);
        robloxCard.addView(drawerRobloxTitle);
        robloxCard.addView(drawerRobloxSub);
        robloxCard.setOnClickListener(v -> { closeDrawer(); onRobloxChipClicked(); });
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(-1, -2);
        rcLp.topMargin = dp(12);
        drawer.addView(robloxCard, rcLp);

        TextView section = text("WORKSPACE", 10, 0xFF666666);
        section.setLetterSpacing(.18f);
        section.setPadding(dp(4), dp(18), 0, dp(6));
        drawer.addView(section, new LinearLayout.LayoutParams(-1, -2));

        addDrawerItem("New playground", "Clear synced chat and start fresh", null, () -> {
            if (agentRunner.isRunning()) agentRunner.cancel();
            agentRunner.resetConversation();
            OceanSharedChatStore.getInstance(this).clear();
            transcriptBox.removeAllViews();
            transcriptScroll.setVisibility(View.GONE);
            heroView.setVisibility(View.VISIBLE);
        });
        addDrawerItem("RoStudio (Roblox)", "Full native 3D/Luau studio + MCP", null,
                () -> RoStudioBridge.launch(this, null));
        drawerAssetsSub = addDrawerItem("Assets & Library", "Synced Terminal meshes, PNGs & Luau", null, this::showLibraryAssetsSheet);
        drawerToolsSub = addDrawerItem("Available Tools", "Run Roblox & connected MCP tools", null, this::showToolsSheet);
        addDrawerItem("Ocean 3D Viewer", "Lightweight GLB / OBJ scene viewer", null,
                () -> startActivity(new Intent(this, OceanStudio3DActivity.class)));
        addDrawerItem("Models & Providers", "Switch synced cloud or local model", null,
                () -> startActivity(new Intent(this, ProvidersConnectActivity.class)));
        addDrawerItem("Agent Control Center", "Leads (1–3), sub-agents & ToolMesh", null,
                () -> startActivity(new Intent(this, AgentControlCenterActivity.class)));
        addDrawerItem("Remote MCP Server", "Cloudflare HTTPS MCP & tool host", null,
                () -> startActivity(new Intent(this, OceanMcpHostActivity.class)));

        View spacer = new View(this);
        drawer.addView(spacer, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView back = pill("←  Back to OceanStudio");
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setPadding(dp(14), 0, dp(14), 0);
        back.setOnClickListener(v -> finish());
        drawer.addView(back, new LinearLayout.LayoutParams(-1, dp(44)));
    }

    private TextView addDrawerItem(String name, String caption, String tag, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setBackground(bg(BLACK, 12, 0));
        TextView a = text(name, 14, WHITE);
        TextView b = text(caption, 11, 0xFF7D7D7D);
        row.addView(a, new LinearLayout.LayoutParams(-1, dp(22)));
        row.addView(b, new LinearLayout.LayoutParams(-1, dp(18)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(54));
        lp.topMargin = dp(3);
        drawer.addView(row, lp);
        row.setOnClickListener(v -> { closeDrawer(); onClick.run(); });
        return b;
    }

    private void refreshSyncedState() {
        ProviderConnectionStore store = new ProviderConnectionStore(this);
        ProviderConnection roblox = findConnected(store, "roblox");
        if (roblox != null) {
            String acct = (roblox.displayAccount != null && !roblox.displayAccount.trim().isEmpty())
                    ? roblox.displayAccount.trim() : "Connected";
            String shortAcct = acct.length() > 14 ? acct.substring(0, 12) + "…" : acct;
            robloxChip.setText("● " + shortAcct);
            robloxChip.setTextColor(MINT);
            robloxChip.setBackground(bg(MINT_BG, 16, MINT));
            if (drawerRobloxTitle != null) drawerRobloxTitle.setText("Roblox · " + acct);
            if (drawerRobloxSub != null) {
                boolean isCookie = roblox.scopes != null && roblox.scopes.contains("session:cookie");
                drawerRobloxSub.setText((isCookie ? "WebView Cookie + CSRF" : "Open Cloud API") + " · Tap to inspect / refresh");
            }
        } else {
            robloxChip.setText("Roblox");
            robloxChip.setTextColor(MUTED);
            robloxChip.setBackground(bg(PANEL_2, 16, BORDER));
            if (drawerRobloxTitle != null) drawerRobloxTitle.setText("Roblox · Not Connected");
            if (drawerRobloxSub != null) drawerRobloxSub.setText("Tap to connect account in Providers");
        }

        int toolCount = ProviderTemplateRegistry.listConnectedTools(this).size();
        if (drawerToolsSub != null) {
            drawerToolsSub.setText(toolCount + " connected provider tool" + (toolCount == 1 ? "" : "s") + " + Ocean Flare");
        }
        int assetCount = new OceanLibraryStore(this).list("all").size();
        if (drawerAssetsSub != null) {
            drawerAssetsSub.setText(assetCount + " saved asset" + (assetCount == 1 ? "" : "s") + " (synced with Terminal)");
        }

        String label = resolveActiveModelLabel();
        if (modelButton != null) {
            String shortLbl = label.length() > 18 ? label.substring(0, 16) + "…" : label;
            modelButton.setText(shortLbl + "  ⌄");
        }
    }

    private String resolveActiveModelLabel() {
        try {
            LocalModelManager lmm = LocalModelManager.getInstance(this);
            if (lmm.isLocalOverrideEnabled() && lmm.getConnectedModel() != null) {
                return lmm.getConnectedModel().displayName;
            }
            SharedPreferences rp = getSharedPreferences("ocean_agent_route", MODE_PRIVATE);
            String prefProv = rp.getString("preferred_provider_id", "");
            String prefModel = rp.getString("preferred_model", "");
            SmartRouter.RouteDecision dec = new SmartRouter().selectRoute(
                    new ProviderConnectionStore(this).listAll(), false, false, true,
                    prefProv.isEmpty() ? null : prefProv, false);
            if (dec != null) {
                if (!prefProv.isEmpty() && prefProv.equalsIgnoreCase(dec.connection.providerId) && !prefModel.isEmpty()) {
                    return prefModel;
                }
                return dec.selectedModel;
            }
        } catch (Throwable ignored) {}
        OceanByokManager byok = new OceanByokManager(this);
        return byok.isVerified() ? byok.getModel() : "Model";
    }

    private ProviderConnection findConnected(ProviderConnectionStore store, String providerId) {
        for (ProviderConnection c : store.listAll()) {
            if (providerId.equalsIgnoreCase(c.providerId) && c.status == ConnectionStatus.CONNECTED) {
                return c;
            }
        }
        return null;
    }

    private void onRobloxChipClicked() {
        ProviderConnectionStore store = new ProviderConnectionStore(this);
        ProviderConnection roblox = findConnected(store, "roblox");
        if (roblox == null) {
            startActivity(new Intent(this, ProvidersConnectActivity.class));
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(4), dp(6), dp(4), dp(4));
        TextView info = text("Account: " + (roblox.displayAccount == null ? "Connected" : roblox.displayAccount)
                + "\nEndpoint: " + (roblox.baseUrl == null ? "https://users.roblox.com" : roblox.baseUrl)
                + "\nMode: " + ((roblox.scopes != null && roblox.scopes.contains("session:cookie"))
                ? "Encrypted .ROBLOSECURITY Cookie + X-CSRF-TOKEN" : "Open Cloud API Key"), 12.5f, MUTED);
        box.addView(info);

        OceanModal.create(this)
                .setTitle("Roblox Account Synced")
                .setExplanation("Your connected Roblox session is active inside Playground and ready for tools.")
                .setCustomView(box)
                .setPositiveButton("Refresh Profile", v -> refreshRobloxProfileLive(roblox))
                .setNegativeButton("Open Providers", v -> startActivity(new Intent(this, ProvidersConnectActivity.class)))
                .show();
    }

    private void refreshRobloxProfileLive(ProviderConnection roblox) {
        Toast.makeText(this, "Fetching Roblox profile…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                boolean isCookie = roblox.scopes != null && roblox.scopes.contains("session:cookie");
                HttpURLConnection http = (HttpURLConnection) new URL("https://users.roblox.com/v1/users/authenticated").openConnection();
                http.setRequestMethod("GET");
                http.setInstanceFollowRedirects(false);
                http.setConnectTimeout(8000);
                http.setReadTimeout(10000);
                http.setRequestProperty("Accept", "application/json");
                boolean authed;
                if (roblox.credentialRef != null && roblox.credentialRef.startsWith("fallback_session_")) {
                    authed = SessionCookieFallback.applyAuthHeader(this, "roblox", http,
                            isCookie ? ProviderTemplateRegistry.VERIFY_COOKIE_SESSION : ProviderTemplateRegistry.VERIFY_BEARER_API);
                } else {
                    String secret = new CredentialVault(this).retrieve(roblox.credentialRef);
                    if (secret != null && !secret.isEmpty()) {
                        if (isCookie) http.setRequestProperty("Cookie", secret);
                        else http.setRequestProperty("x-api-key", secret);
                        authed = true;
                    } else authed = false;
                }
                if (!authed) {
                    http.disconnect();
                    ui.post(() -> Toast.makeText(this, "Roblox credential unavailable in Keystore", Toast.LENGTH_LONG).show());
                    return;
                }
                int code = http.getResponseCode();
                InputStream in = code >= 200 && code < 300 ? http.getInputStream() : http.getErrorStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                if (in != null) {
                    byte[] b = new byte[2048]; int n;
                    while ((n = in.read(b)) >= 0) buf.write(b, 0, n);
                }
                http.disconnect();
                String body = buf.toString("UTF-8");
                if (code == 200) {
                    JSONObject obj = new JSONObject(body);
                    String name = obj.optString("name", "");
                    String display = obj.optString("displayName", name);
                    long uid = obj.optLong("id", 0L);
                    String label = display.isEmpty() ? ("Roblox #" + uid) : (display + (uid > 0 ? " (@" + name + ")" : ""));
                    ProviderConnectionStore store = new ProviderConnectionStore(this);
                    ProviderConnection updated = new ProviderConnection(
                            roblox.id, roblox.providerId, label, roblox.strategy, roblox.status,
                            roblox.baseUrl, roblox.selectedModel, roblox.credentialRef,
                            roblox.cliSessionRef, roblox.scopes, roblox.expiresAtEpochMs,
                            roblox.quota, roblox.models, System.currentTimeMillis());
                    store.save(updated);
                    ui.post(() -> {
                        refreshSyncedState();
                        appendMessage("tool", "Roblox profile verified: " + label + " (ID " + uid + ")");
                        Toast.makeText(this, "Synced: " + label, Toast.LENGTH_SHORT).show();
                    });
                } else {
                    ui.post(() -> Toast.makeText(this, "Roblox verify HTTP " + code, Toast.LENGTH_LONG).show());
                }
            } catch (Throwable t) {
                ui.post(() -> Toast.makeText(this, "Profile refresh failed: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "playground-roblox-profile").start();
    }

    private void syncWorkspaceAssetsAsync(boolean notify) {
        new Thread(() -> {
            int added = new OceanLibraryStore(this).scanAndSyncWorkspace(this);
            ui.post(() -> {
                refreshSyncedState();
                if (notify) {
                    Toast.makeText(this, added > 0
                            ? "Synced " + added + " new Terminal asset(s) into Library"
                            : "Library already up to date with Terminal", Toast.LENGTH_SHORT).show();
                }
            });
        }, "playground-lib-sync").start();
    }

    private void showLibraryAssetsSheet() {
        syncWorkspaceAssetsAsync(false);
        OceanLibraryStore store = new OceanLibraryStore(this);
        List<JSONObject> items = store.list("all");

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        LinearLayout topBtns = new LinearLayout(this);
        topBtns.setOrientation(LinearLayout.HORIZONTAL);
        TextView syncBtn = pill("↻ Sync Terminal");
        syncBtn.setTextColor(MINT);
        syncBtn.setBackground(bg(MINT_BG, 12, MINT));
        syncBtn.setOnClickListener(v -> {
            syncWorkspaceAssetsAsync(true);
            Toast.makeText(this, "Scanning ~/ and ~/projects…", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, dp(38), 1);
        bLp.rightMargin = dp(6);
        topBtns.addView(syncBtn, bLp);
        TextView fullBtn = pill("Open Full Library");
        fullBtn.setOnClickListener(v -> startActivity(new Intent(this, OceanLibraryActivity.class)));
        topBtns.addView(fullBtn, new LinearLayout.LayoutParams(0, dp(38), 1));
        sheet.addView(topBtns);

        if (items.isEmpty()) {
            TextView empty = text("\nNo assets yet. Create PNG/JPG/OBJ/GLB/Luau files in Ocean Terminal or Ocean Flare and tap Sync Terminal.", 12.5f, MUTED);
            sheet.addView(empty);
        } else {
            int shown = 0;
            for (JSONObject item : items) {
                if (++shown > 25) break;
                String name = item.optString("name", "asset");
                String cat = item.optString("category", "other");
                String path = item.optString("path", "");
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                row.setBackground(bg(PANEL_2, 10, BORDER));
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
                rLp.topMargin = dp(8);
                TextView t = text(name + "  [" + cat + "]", 13f, WHITE);
                t.setTypeface(null, Typeface.BOLD);
                TextView sub = text(path + " · Tap to attach to prompt", 10.5f, MUTED);
                row.addView(t);
                row.addView(sub);
                row.setOnClickListener(v -> {
                    if (!attachedLibraryNames.contains(name)) {
                        attachedLibraryNames.add(name);
                        if (composerInput != null) {
                            String cur = composerInput.getText().toString();
                            composerInput.setText((cur.isEmpty() ? "" : cur + " ") + "[Asset: " + path + "] ");
                        }
                        Toast.makeText(this, "Attached " + name, Toast.LENGTH_SHORT).show();
                    }
                });
                row.setOnLongClickListener(v -> {
                    Intent vp = new Intent(this, OceanViewportActivity.class);
                    vp.putExtra("path", path);
                    startActivity(vp);
                    return true;
                });
                sheet.addView(row, rLp);
            }
        }

        Dialog d = OceanModal.create(this)
                .setTitle("Library & Terminal Assets (" + items.size() + ")")
                .setExplanation("Meshes, PNGs, textures, and Luau VFX saved from Terminal sync here automatically. Tap to reference in prompt; long-press to open Viewport.")
                .setCustomView(sheet)
                .setNegativeButton("Close", null)
                .show();
        if (d.getWindow() != null) d.getWindow().setGravity(Gravity.BOTTOM);
    }

    private void showToolsSheet() {
        List<ProviderTemplateRegistry.ConnectedTool> tools = ProviderTemplateRegistry.listConnectedTools(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);

        TextView builtInHdr = text("OCEAN BUILT-IN TOOLS", 10.5f, MUTED);
        builtInHdr.setTypeface(null, Typeface.BOLD);
        sheet.addView(builtInHdr);

        TextView mcpRow = pill("Open Remote MCP Server (Cloudflare HTTPS)");
        mcpRow.setTextColor(MINT);
        mcpRow.setBackground(bg(MINT_BG, 10, MINT));
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(-1, dp(40));
        mLp.topMargin = dp(6);
        sheet.addView(mcpRow, mLp);
        mcpRow.setOnClickListener(v -> startActivity(new Intent(this, OceanMcpHostActivity.class)));

        TextView provHdr = text("CONNECTED PROVIDER TOOLS (" + tools.size() + ")", 10.5f, MUTED);
        provHdr.setTypeface(null, Typeface.BOLD);
        provHdr.setPadding(0, dp(12), 0, dp(4));
        sheet.addView(provHdr);

        if (tools.isEmpty()) {
            TextView empty = text("No external provider tools connected yet. Connect Roblox, Cloudflare, Vercel, or GitHub in Providers.", 12.5f, MUTED);
            sheet.addView(empty);
            TextView openProv = pill("Connect Providers");
            LinearLayout.LayoutParams opLp = new LinearLayout.LayoutParams(-1, dp(40));
            opLp.topMargin = dp(10);
            sheet.addView(openProv, opLp);
            openProv.setOnClickListener(v -> startActivity(new Intent(this, ProvidersConnectActivity.class)));
        } else {
            for (ProviderTemplateRegistry.ConnectedTool ct : tools) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                row.setBackground(bg(PANEL_2, 10, BORDER));
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
                rLp.topMargin = dp(6);
                TextView t = text(ct.spec.name + "  (" + ct.spec.method + ")", 12.5f, WHITE);
                t.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                TextView sub = text("[" + ct.providerName + "] " + ct.spec.description, 11f, MUTED);
                row.addView(t);
                row.addView(sub);
                if ("GET".equalsIgnoreCase(ct.spec.method) && !ct.spec.path.contains("{")) {
                    row.setOnClickListener(v -> runConnectedGetTool(ct));
                } else {
                    row.setOnClickListener(v -> {
                        if (composerInput != null) {
                            composerInput.setText("Run tool " + ct.spec.name + " (" + ct.providerName + ") — " + ct.spec.description);
                            composerInput.requestFocus();
                        }
                    });
                }
                sheet.addView(row, rLp);
            }
        }

        OceanModal.create(this)
                .setTitle("Playground Available Tools")
                .setExplanation("Tap any GET tool without parameters to run it live using your encrypted Keystore session.")
                .setCustomView(sheet)
                .setNegativeButton("Close", null)
                .show();
    }

    private void runConnectedGetTool(ProviderTemplateRegistry.ConnectedTool ct) {
        appendMessage("user", "Run tool: " + ct.spec.name);
        new Thread(() -> {
            try {
                ProviderConnection conn = new ProviderConnectionStore(this).findByProviderId(ct.providerId);
                if (conn == null || conn.status != ConnectionStatus.CONNECTED) {
                    ui.post(() -> appendMessage("error", ct.providerName + " is not connected."));
                    return;
                }
                String base = ct.baseUrl.endsWith("/") ? ct.baseUrl.substring(0, ct.baseUrl.length() - 1) : ct.baseUrl;
                String target = ct.spec.path.startsWith("http") ? ct.spec.path : (base + ct.spec.path);
                HttpURLConnection http = (HttpURLConnection) new URL(target).openConnection();
                http.setRequestMethod("GET");
                http.setInstanceFollowRedirects(false);
                http.setConnectTimeout(10000);
                http.setReadTimeout(15000);
                http.setRequestProperty("Accept", "application/json");
                boolean isCookie = conn.scopes != null && conn.scopes.contains("session:cookie");
                if (conn.credentialRef != null && conn.credentialRef.startsWith("fallback_session_")) {
                    SessionCookieFallback.applyAuthHeader(this, conn.providerId, http,
                            isCookie ? ProviderTemplateRegistry.VERIFY_COOKIE_SESSION : ProviderTemplateRegistry.VERIFY_BEARER_API);
                } else {
                    String secret = new CredentialVault(this).retrieve(conn.credentialRef);
                    if (secret != null && !secret.isEmpty()) {
                        String hdr = ct.apiKeyHeader == null || ct.apiKeyHeader.isEmpty() ? "Authorization" : ct.apiKeyHeader;
                        if ("Authorization".equalsIgnoreCase(hdr)) {
                            http.setRequestProperty("Authorization", secret.startsWith("Bearer ") ? secret : "Bearer " + secret);
                        } else {
                            http.setRequestProperty(hdr, secret);
                        }
                    }
                }
                int code = http.getResponseCode();
                InputStream in = code >= 200 && code < 400 ? http.getInputStream() : http.getErrorStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                if (in != null) {
                    byte[] b = new byte[4096]; int n;
                    while ((n = in.read(b)) >= 0 && buf.size() < 16384) buf.write(b, 0, n);
                }
                http.disconnect();
                String body = buf.toString("UTF-8");
                if (body.length() > 1400) body = body.substring(0, 1400) + "\n…[truncated]";
                String finalBody = body;
                ui.post(() -> appendMessage("tool", ct.spec.name + " · HTTP " + code + "\n" + finalBody));
            } catch (Throwable t) {
                ui.post(() -> appendMessage("error", ct.spec.name + " failed: " + t.getMessage()));
            }
        }, "playground-tool-run").start();
    }

    private void submitPrompt() {
        String q = composerInput == null ? "" : composerInput.getText().toString().trim();
        if (q.isEmpty() && attachments.isEmpty()) return;
        StringBuilder enriched = new StringBuilder(q);
        if (!attachments.isEmpty()) {
            enriched.append("\n[Attached files: ");
            for (int i = 0; i < attachments.size(); i++) {
                if (i > 0) enriched.append(", ");
                enriched.append(displayName(attachments.get(i)));
            }
            enriched.append("]");
        }
        String sent = enriched.toString().trim();
        composerInput.setText("");
        appendMessage("user", sent);
        agentRunner.processPrompt(sent, new OceanAgentRunner.AgentCallback() {
            @Override public void onThought(String thought) { /* compact status only */ }
            @Override public void onToolStart(String toolName, String command) {
                ui.post(() -> appendMessage("tool", "▶ " + toolName + ": " + command));
            }
            @Override public void onToolOutput(String outputChunk) {}
            @Override public void onToolComplete(int exitCode) {}
            @Override public void onResponse(String response) { ui.post(() -> appendMessage("assistant", response)); }
            @Override public void onError(String error) { ui.post(() -> appendMessage("error", error)); }
        });
    }

    private void appendMessage(String role, String body) {
        OceanSharedChatStore.Entry entry = OceanSharedChatStore.getInstance(this).append(role, "playground", "", body);
        lastSyncedChatSignature = entry.id + ":" + OceanSharedChatStore.getInstance(this).list().size();
        renderMessageCard(role, "playground", body);
    }

    private void syncTranscriptFromSharedStore() {
        if (transcriptBox == null) return;
        List<OceanSharedChatStore.Entry> entries = OceanSharedChatStore.getInstance(this).list();
        String sig = entries.isEmpty() ? "" : (entries.get(entries.size() - 1).id + ":" + entries.size());
        if (sig.equals(lastSyncedChatSignature)) return;
        lastSyncedChatSignature = sig;
        transcriptBox.removeAllViews();
        if (entries.isEmpty()) {
            if (heroView != null) heroView.setVisibility(View.VISIBLE);
            if (transcriptScroll != null) transcriptScroll.setVisibility(View.GONE);
            return;
        }
        for (OceanSharedChatStore.Entry e : entries) {
            renderMessageCard(e.role, e.source, e.text);
        }
    }

    private void renderMessageCard(String role, String source, String body) {
        if (heroView != null) heroView.setVisibility(View.GONE);
        if (transcriptScroll != null) transcriptScroll.setVisibility(View.VISIBLE);
        TextView card = new TextView(this);
        String prefix = "main".equals(source) && ("user".equals(role) || "assistant".equals(role)) ? "[Main] " : "";
        card.setText(prefix + body);
        card.setTextSize("tool".equals(role) ? 11.5f : 13.5f);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        if ("user".equals(role)) {
            card.setTextColor(WHITE);
            card.setBackground(bg(PANEL_2, 14, BORDER));
        } else if ("tool".equals(role)) {
            card.setTypeface(Typeface.MONOSPACE);
            card.setTextColor(MINT);
            card.setBackground(bg(MINT_BG, 12, 0xFF1A4A3E));
        } else if ("error".equals(role)) {
            card.setTextColor(0xFFEF6B6B);
            card.setBackground(bg(0xFF261214, 12, 0xFF5A2528));
        } else {
            card.setTextColor(WHITE);
            card.setBackground(bg(PANEL, 14, 0xFF232323));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(8);
        transcriptBox.addView(card, lp);
        transcriptScroll.post(() -> transcriptScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void openDrawer() {
        refreshSyncedState();
        scrim.setAlpha(0f); scrim.setVisibility(View.VISIBLE); scrim.animate().alpha(1f).setDuration(160).start();
        drawer.animate().translationX(0).setDuration(210).start();
    }

    private void closeDrawer() {
        int width = drawer.getWidth() > 0 ? drawer.getWidth() : dp(292);
        scrim.animate().alpha(0f).setDuration(150).start();
        drawer.animate().translationX(-width).setDuration(180).withEndAction(() -> scrim.setVisibility(View.GONE)).start();
    }

    private void chooseFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "image/*", "video/*", "audio/*", "application/octet-stream",
                "model/gltf-binary", "model/gltf+json", "application/pdf", "text/plain", "application/zip"
        });
        startActivityForResult(i, PICK_ATTACHMENTS);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_ATTACHMENTS || resultCode != RESULT_OK || data == null) return;
        if (data.getData() != null) addAttachment(data.getData());
        ClipData clips = data.getClipData();
        if (clips != null) for (int n = 0; n < clips.getItemCount(); n++) addAttachment(clips.getItemAt(n).getUri());
        renderAttachments();
    }

    private void addAttachment(Uri uri) {
        if (uri == null || attachments.contains(uri)) return;
        attachments.add(uri);
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Throwable ignored) {}
    }

    private void renderAttachments() {
        attachmentStrip.removeAllViews();
        for (Uri uri : attachments) {
            String label = displayName(uri);
            if (label.length() > 24) label = "…" + label.substring(label.length() - 23);
            TextView chip = pill(label + "  ×");
            chip.setTextSize(11);
            chip.setOnClickListener(v -> { attachments.remove(uri); renderAttachments(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(32)); lp.rightMargin = dp(6);
            attachmentStrip.addView(chip, lp);
        }
        View scroll = findViewById(R.id.playground_attachment_scroll);
        if (scroll != null) scroll.setVisibility(attachments.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private String displayName(Uri uri) {
        String fallback = uri.getLastPathSegment();
        if (fallback == null || fallback.trim().isEmpty()) fallback = "Asset";
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.trim().isEmpty()) return name;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return fallback;
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelableArrayList("playground_attachments", new ArrayList<>(attachments));
    }

    @Override protected void onRestoreInstanceState(Bundle state) {
        super.onRestoreInstanceState(state);
        ArrayList<Uri> saved = state.getParcelableArrayList("playground_attachments");
        if (saved != null) { attachments.clear(); attachments.addAll(saved); renderAttachments(); }
    }

    private void showModels(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        SharedPreferences routePrefs = getSharedPreferences("ocean_agent_route", MODE_PRIVATE);
        List<String[]> picks = new ArrayList<>();
        for (ProviderConnection c : new ProviderConnectionStore(this).listAll()) {
            if (c.status != ConnectionStatus.CONNECTED || !SmartRouter.isChatCapable(c)) continue;
            String activeModel = c.selectedModel != null && !c.selectedModel.isEmpty() ? c.selectedModel : "default";
            menu.getMenu().add(0, picks.size(), picks.size(), c.providerId + " · " + activeModel);
            picks.add(new String[]{c.providerId, activeModel});
            if (c.models != null) {
                int extra = 0;
                for (ModelDescriptor md : c.models) {
                    if (md == null || md.id == null || md.id.equals(activeModel)) continue;
                    if (++extra > 3) break;
                    menu.getMenu().add(0, picks.size(), picks.size(), "  ↳ " + md.id);
                    picks.add(new String[]{c.providerId, md.id});
                }
            }
        }
        if (picks.isEmpty()) {
            OceanByokManager manager = new OceanByokManager(this);
            if (manager.isVerified()) {
                menu.getMenu().add(0, -1, 0, manager.getModel());
            }
        }
        menu.getMenu().add(0, -2, 99, "Manage Providers & Models…");
        menu.setOnMenuItemClickListener(item -> {
            int idx = item.getItemId();
            if (idx == -2) {
                startActivity(new Intent(this, ProvidersConnectActivity.class));
            } else if (idx >= 0 && idx < picks.size()) {
                String[] p = picks.get(idx);
                routePrefs.edit()
                        .putString("preferred_provider_id", p[0])
                        .putString("preferred_model", p[1])
                        .apply();
                refreshSyncedState();
                Toast.makeText(this, "Switched to " + p[0] + " · " + p[1], Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        menu.show();
    }

    @Override public void onBackPressed() {
        if (drawer != null && drawer.getTranslationX() == 0) closeDrawer(); else super.onBackPressed();
    }

    /** Original Ocean mark: a rotated solid tile with an off-axis cut-out. */
    private static final class PlaygroundMark extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        PlaygroundMark(Activity c) { super(c); }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f, s = Math.min(w, h) * .60f;
            c.save(); c.rotate(17, cx, cy);
            paint.setColor(WHITE);
            Path outer = new Path();
            outer.moveTo(cx - s * .52f, cy - s * .42f); outer.lineTo(cx + s * .44f, cy - s * .52f);
            outer.lineTo(cx + s * .52f, cy + s * .42f); outer.lineTo(cx - s * .44f, cy + s * .52f); outer.close();
            c.drawPath(outer, paint);
            paint.setColor(BLACK);
            float hole = s * .18f;
            Path cut = new Path();
            cut.moveTo(cx - hole * .95f, cy - hole);
            cut.lineTo(cx + hole, cy - hole * .78f);
            cut.lineTo(cx + hole * .78f, cy + hole);
            cut.lineTo(cx - hole, cy + hole * .82f);
            cut.close();
            c.drawPath(cut, paint);
            c.restore();
        }
    }
}
