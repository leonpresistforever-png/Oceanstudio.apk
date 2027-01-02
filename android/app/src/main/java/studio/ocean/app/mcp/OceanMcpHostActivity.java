package studio.ocean.app.mcp;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import org.json.JSONObject;
import studio.ocean.app.PluginCenterActivity;
import studio.ocean.app.library.OceanLibraryActivity;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.ProvidersConnectActivity;
import studio.ocean.app.render.OceanViewportActivity;

/**
 * Ocean Dark Studio control plane exposing Ocean Terminal, Asset Library,
 * Ocean Flare VFX tools, and live 2D/3D Viewport over an online Cloudflare HTTPS MCP URL.
 */
public final class OceanMcpHostActivity extends AppCompatActivity {
    private static final int BG_CANVAS = 0xFF0B0F11;
    private static final int BG_CARD = 0xFF131A1E;
    private static final int BG_CONSOLE = 0xFF070A0C;
    private static final int BG_ELEVATED = 0xFF182227;
    private static final int STROKE_SUBTLE = 0xFF212E34;
    private static final int ACCENT_MINT = 0xFF2ED4A7;
    private static final int ACCENT_MINT_BG = 0xFF123029;
    private static final int ACCENT_AMBER = 0xFFF5B942;
    private static final int ACCENT_AMBER_BG = 0xFF2B2210;
    private static final int ACCENT_DANGER = 0xFFEF6B6B;
    private static final int TEXT_PRIMARY = 0xFFF1F5F7;
    private static final int TEXT_MUTED = 0xFF8C9AA2;
    private static final int TEXT_ON_MINT = 0xFF052019;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private OceanMcpHostService service;
    private boolean bound;

    private View statusDot;
    private TextView statusText, urlText, tokenText, logText, reqCountText, cfBadge, relayProbeText;
    private ProgressBar installBar;
    private EditText relayUrlInput, namedTokenInput;
    private LinearLayout cardBatch, cardSession, cardSingle;
    private String selectedApproval = "batch-approved";

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            updateUi();
            ui.postDelayed(this, 750);
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((OceanMcpHostService.LocalBinder) binder).service();
            bound = true;
            updateUi();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG_CANVAS);
        getWindow().setNavigationBarColor(BG_CANVAS);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(BG_CANVAS);

        // Header bar
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(10));
        Button back = chipBtn("←", false, 0);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(40), dp(36));
        backLp.rightMargin = dp(12);
        back.setLayoutParams(backLp);
        back.setPadding(0, 0, 0, 0);
        back.setTextSize(16f);
        back.setOnClickListener(v -> finish());
        header.addView(back);

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        TextView title = label("Remote MCP Server", 20f, TEXT_PRIMARY);
        title.setTypeface(null, Typeface.BOLD);
        TextView sub = label("MCP 2025-03-26  ·  CLOUDFLARE HTTPS", 10f, TEXT_MUTED);
        sub.setLetterSpacing(0.08f);
        sub.setTypeface(Typeface.MONOSPACE);
        titleWrap.addView(title);
        titleWrap.addView(sub);
        header.addView(titleWrap, new LinearLayout.LayoutParams(0, -2, 1f));

        boolean hasCf = CloudflaredInstaller.isInstalled(this);
        cfBadge = new TextView(this);
        cfBadge.setText(hasCf ? "cloudflared ✓" : "install cf");
        cfBadge.setTextSize(10f);
        cfBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        cfBadge.setTextColor(hasCf ? ACCENT_MINT : TEXT_MUTED);
        cfBadge.setPadding(dp(10), dp(5), dp(10), dp(5));
        cfBadge.setBackground(box(hasCf ? ACCENT_MINT_BG : BG_ELEVATED, 999, hasCf ? ACCENT_MINT : STROKE_SUBTLE));
        cfBadge.setOnClickListener(v -> preinstallCloudflared());
        header.addView(cfBadge);
        outer.addView(header);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(4), dp(16), dp(28));

        // Hero status card
        LinearLayout hero = cardBox();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        statusDot.setBackground(box(0xFF64748B, 999, 0));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.rightMargin = dp(8);
        statusRow.addView(statusDot, dotLp);
        statusText = label("Stopped", 16f, TEXT_PRIMARY);
        statusText.setTypeface(null, Typeface.BOLD);
        statusRow.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1f));
        int initTools = OceanMcpHostService.BUILTIN_TOOL_COUNT + ProviderTemplateRegistry.listConnectedTools(this).size();
        reqCountText = label("0 reqs · " + initTools + " tools", 11f, TEXT_MUTED);
        reqCountText.setTypeface(Typeface.MONOSPACE);
        statusRow.addView(reqCountText);
        hero.addView(statusRow);

        installBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        installBar.setMax(100);
        installBar.setProgress(0);
        installBar.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            installBar.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT_MINT));
            installBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(BG_ELEVATED));
        }
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(-1, dp(6));
        pbLp.topMargin = dp(10);
        hero.addView(installBar, pbLp);
        hero.addView(space(12));

        // Endpoint monospace console box
        LinearLayout epBox = new LinearLayout(this);
        epBox.setOrientation(LinearLayout.VERTICAL);
        epBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        epBox.setBackground(box(BG_CONSOLE, 12, STROKE_SUBTLE));
        urlText = label("HTTPS URL  —", 12f, ACCENT_MINT);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        tokenText = label("Bearer     —", 11f, TEXT_MUTED);
        tokenText.setTypeface(Typeface.MONOSPACE);
        tokenText.setTextIsSelectable(true);
        tokenText.setPadding(0, dp(4), 0, 0);
        epBox.addView(urlText);
        epBox.addView(tokenText);
        hero.addView(epBox);
        hero.addView(space(10));

        // Copy chips
        LinearLayout copyRow = new LinearLayout(this);
        Button copyUrl = chipBtn("Copy URL", false, 0);
        copyUrl.setOnClickListener(v -> copy("Ocean MCP URL", activeUrl()));
        Button copyTok = chipBtn("Copy Token", false, 0);
        copyTok.setOnClickListener(v -> copy("Ocean MCP Token", service == null ? "" : service.getBearerToken()));
        Button copyCfg = chipBtn("Copy JSON", false, ACCENT_MINT);
        copyCfg.setOnClickListener(v -> copy("Ocean MCP Config", service == null ? "{}" : service.buildClientConfigJson()));
        Button copyCurl = chipBtn("Copy cURL", false, 0);
        copyCurl.setOnClickListener(v -> copy("Ocean MCP cURL", service == null ? "" : service.buildCurlSnippet()));
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        copyLp.rightMargin = dp(5);
        copyRow.addView(copyUrl, copyLp);
        copyRow.addView(copyTok, copyLp);
        copyRow.addView(copyCfg, copyLp);
        copyRow.addView(copyCurl, new LinearLayout.LayoutParams(0, dp(36), 1f));
        hero.addView(copyRow);
        root.addView(hero);
        root.addView(space(12));

        // Primary CTA + Local / Stop
        Button startHttps = primaryBtn("One-Tap Activate MCP Server (Cloudflare)");
        startHttps.setOnClickListener(v -> startServer(true));
        root.addView(startHttps, new LinearLayout.LayoutParams(-1, dp(50)));
        root.addView(space(8));

        LinearLayout secRow = new LinearLayout(this);
        Button startLocal = chipBtn("Local Only (127.0.0.1)", false, 0);
        startLocal.setOnClickListener(v -> startServer(false));
        Button stopBtn = chipBtn("Stop & Revoke", false, ACCENT_DANGER);
        stopBtn.setOnClickListener(v -> {
            if (service != null) service.stopHost();
            updateUi();
        });
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(42), 1f);
        half.rightMargin = dp(8);
        secRow.addView(startLocal, half);
        secRow.addView(stopBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        root.addView(secRow);
        root.addView(space(16));

        // Approval Mode cards
        root.addView(sectionLabel("APPROVAL MODE  ·  BATCH PREVENTS PROMPT SPAM"));
        root.addView(space(6));
        cardBatch = approvalCard("batch-approved", "Batch Approved", "RECOMMENDED", "One approval covers multi-command AI batches.");
        cardSession = approvalCard("full-session", "Full Session", "TRUSTED", "Auto-approves all commands until stopped.");
        cardSingle = approvalCard("per-command", "Per-Command Only", "STRICT", "Blocks batch exec; prompts on single actions.");
        root.addView(cardBatch);
        root.addView(space(8));
        root.addView(cardSession);
        root.addView(space(8));
        root.addView(cardSingle);
        refreshApprovalCards();
        root.addView(space(16));

        // Cloudflare Relay settings
        root.addView(sectionLabel("CLOUDFLARE ENDPOINT CONFIGURATION"));
        root.addView(space(6));
        LinearLayout cfCard = cardBox();
        cfCard.addView(label("Cloudflare Worker Relay URL (Durable Object)", 13f, TEXT_PRIMARY));
        cfCard.addView(label("Pre-connected to your live Cloudflare Worker relay. Clear this field only if you prefer auto-installed cloudflared (*.trycloudflare.com).", 11f, TEXT_MUTED));
        cfCard.addView(space(8));
        LinearLayout relayRow = new LinearLayout(this);
        relayRow.setGravity(Gravity.CENTER_VERTICAL);
        relayUrlInput = darkInput(OceanMcpHostService.DEFAULT_CLOUDFLARE_RELAY_URL);
        String savedRelay = getSharedPreferences("ocean_mcp_host", MODE_PRIVATE).getString("relay_url", "");
        relayUrlInput.setText(savedRelay.isEmpty() ? OceanMcpHostService.DEFAULT_CLOUDFLARE_RELAY_URL : savedRelay);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, -2, 1f);
        rLp.rightMargin = dp(8);
        relayRow.addView(relayUrlInput, rLp);
        Button testRelayBtn = chipBtn("Test /health", false, ACCENT_MINT);
        testRelayBtn.setOnClickListener(v -> testRelayHealth());
        relayRow.addView(testRelayBtn, new LinearLayout.LayoutParams(-2, dp(40)));
        cfCard.addView(relayRow);
        relayProbeText = label("", 11f, TEXT_MUTED);
        relayProbeText.setTypeface(Typeface.MONOSPACE);
        relayProbeText.setVisibility(View.GONE);
        relayProbeText.setPadding(0, dp(6), 0, 0);
        cfCard.addView(relayProbeText);
        cfCard.addView(space(10));
        cfCard.addView(label("cloudflared Named Tunnel Token (Optional)", 12f, TEXT_MUTED));
        cfCard.addView(space(6));
        namedTokenInput = darkInput("Leave blank for Relay or *.trycloudflare.com");
        cfCard.addView(namedTokenInput);
        root.addView(cfCard);
        root.addView(space(14));

        // Quick studio jumps
        LinearLayout jumpRow = new LinearLayout(this);
        Button openLib = chipBtn("Library", false, 0);
        openLib.setOnClickListener(v -> startActivity(new Intent(this, OceanLibraryActivity.class)));
        Button openVp = chipBtn("Viewport", false, 0);
        openVp.setOnClickListener(v -> startActivity(new Intent(this, OceanViewportActivity.class)));
        Button openAuth = chipBtn("Providers", false, 0);
        openAuth.setOnClickListener(v -> startActivity(new Intent(this, ProvidersConnectActivity.class)));
        Button openMcps = chipBtn("MCPs", false, ACCENT_MINT);
        openMcps.setOnClickListener(v -> {
            Intent i = new Intent(this, PluginCenterActivity.class);
            i.putExtra("hub_section", "mcps");
            startActivity(i);
        });
        LinearLayout.LayoutParams quarter = new LinearLayout.LayoutParams(0, dp(38), 1f);
        quarter.rightMargin = dp(6);
        jumpRow.addView(openLib, quarter);
        jumpRow.addView(openVp, quarter);
        jumpRow.addView(openAuth, quarter);
        jumpRow.addView(openMcps, new LinearLayout.LayoutParams(0, dp(38), 1f));
        root.addView(jumpRow);
        root.addView(space(16));

        // Live console
        root.addView(sectionLabel("LIVE MCP ACTIVITY CONSOLE"));
        root.addView(space(6));
        LinearLayout logCard = new LinearLayout(this);
        logCard.setOrientation(LinearLayout.VERTICAL);
        logCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        logCard.setBackground(box(BG_CONSOLE, 14, STROKE_SUBTLE));
        logText = label("$ waiting for server activation…", 11f, 0xFF9CD4C4);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setLineSpacing(dp(2), 1.0f);
        logCard.addView(logText);
        root.addView(logCard);

        scroll.addView(root);
        outer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(outer);

        Intent svc = new Intent(this, OceanMcpHostService.class);
        bindService(svc, conn, Context.BIND_AUTO_CREATE);
    }

    private LinearLayout approvalCard(String mode, String title, String badgeText, String subtitle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = label(title, 14f, TEXT_PRIMARY);
        t.setTypeface(null, Typeface.BOLD);
        top.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView b = label(badgeText, 9f, ACCENT_MINT);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        b.setPadding(dp(7), dp(3), dp(7), dp(3));
        b.setBackground(box(ACCENT_MINT_BG, 999, 0));
        top.addView(b);
        card.addView(top);
        TextView sub = label(subtitle, 11f, TEXT_MUTED);
        sub.setPadding(0, dp(3), 0, 0);
        card.addView(sub);
        card.setOnClickListener(v -> {
            selectedApproval = mode;
            if (service != null) service.setApprovalMode(mode);
            refreshApprovalCards();
        });
        return card;
    }

    private void refreshApprovalCards() {
        cardBatch.setBackground(box("batch-approved".equals(selectedApproval) ? ACCENT_MINT_BG : BG_CARD, 14,
                "batch-approved".equals(selectedApproval) ? ACCENT_MINT : STROKE_SUBTLE));
        cardSession.setBackground(box("full-session".equals(selectedApproval) ? ACCENT_MINT_BG : BG_CARD, 14,
                "full-session".equals(selectedApproval) ? ACCENT_MINT : STROKE_SUBTLE));
        cardSingle.setBackground(box("per-command".equals(selectedApproval) ? ACCENT_MINT_BG : BG_CARD, 14,
                "per-command".equals(selectedApproval) ? ACCENT_MINT : STROKE_SUBTLE));
    }

    @Override protected void onResume() { super.onResume(); ui.post(refresh); }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onDestroy() {
        ui.removeCallbacks(refresh);
        if (bound) { unbindService(conn); bound = false; }
        super.onDestroy();
    }

    private void startServer(boolean withTunnel) {
        String relayUrl = withTunnel ? relayUrlInput.getText().toString().trim() : "";
        if (withTunnel) {
            getSharedPreferences("ocean_mcp_host", MODE_PRIVATE).edit().putString("relay_url", relayUrl).apply();
        }
        String namedToken = namedTokenInput.getText().toString();
        String mode = selectedApproval;
        Intent svc = new Intent(this, OceanMcpHostService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);
        if (service != null) {
            service.startHost(withTunnel, namedToken, relayUrl, mode);
            updateUi();
        } else {
            ui.postDelayed(() -> {
                if (service != null) {
                    service.startHost(withTunnel, namedToken, relayUrl, mode);
                    updateUi();
                }
            }, 300);
        }
    }

    private String activeUrl() {
        if (service == null || !service.isRunning()) return "";
        return service.getPublicUrl().isEmpty() ? service.getLocalUrl() : service.getPublicUrl();
    }

    private void preinstallCloudflared() {
        if (CloudflaredInstaller.isInstalled(this)) {
            String v = CloudflaredInstaller.getInstalledVersion(this);
            Toast.makeText(this, "cloudflared " + v + " already installed & verified", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent svc = new Intent(this, OceanMcpHostService.class);
        startService(svc);
        if (service != null) {
            service.installCloudflaredAsync();
            updateUi();
        } else {
            Toast.makeText(this, "Starting background installer…", Toast.LENGTH_SHORT).show();
            ui.postDelayed(() -> {
                if (service != null) {
                    service.installCloudflaredAsync();
                    updateUi();
                }
            }, 300);
        }
    }

    private void testRelayHealth() {
        String url = relayUrlInput.getText().toString().trim();
        if (url.isEmpty()) {
            relayProbeText.setVisibility(View.VISIBLE);
            relayProbeText.setTextColor(ACCENT_AMBER);
            relayProbeText.setText("Enter " + OceanMcpHostService.DEFAULT_CLOUDFLARE_RELAY_URL + " (or leave blank to use auto-installed cloudflared).");
            return;
        }
        relayProbeText.setVisibility(View.VISIBLE);
        relayProbeText.setTextColor(TEXT_MUTED);
        relayProbeText.setText("Probing " + url + "/health …");
        new Thread(() -> {
            JSONObject r = OceanMcpHostService.probeRelayHealth(url);
            runOnUiThread(() -> {
                if (r.optBoolean("ok", false)) {
                    relayProbeText.setTextColor(ACCENT_MINT);
                    String svc = r.optString("service", "relay");
                    String proto = r.optString("protocolVersion", "");
                    relayProbeText.setText("OK · HTTP " + r.optInt("httpStatus") + " · " + r.optLong("latencyMs")
                            + " ms · " + svc + (proto.isEmpty() ? "" : " (" + proto + ")"));
                } else {
                    relayProbeText.setTextColor(ACCENT_DANGER);
                    String err = r.optString("error", "HTTP " + r.optInt("httpStatus"));
                    relayProbeText.setText("Failed · " + err);
                }
            });
        }, "ocean-relay-probe").start();
    }

    private void updateUi() {
        boolean installing = service != null && service.isInstallingCloudflared();
        boolean hasCf = CloudflaredInstaller.isInstalled(this);
        if (installing) {
            int pct = service.getInstallProgressPct();
            cfBadge.setText("installing " + pct + "%");
            cfBadge.setTextColor(ACCENT_AMBER);
            cfBadge.setBackground(box(ACCENT_AMBER_BG, 999, ACCENT_AMBER));
            installBar.setVisibility(View.VISIBLE);
            installBar.setProgress(Math.max(2, pct));
        } else if (hasCf) {
            cfBadge.setText("cloudflared ✓");
            cfBadge.setTextColor(ACCENT_MINT);
            cfBadge.setBackground(box(ACCENT_MINT_BG, 999, ACCENT_MINT));
            installBar.setVisibility(View.GONE);
        } else {
            cfBadge.setText("install cf");
            cfBadge.setTextColor(TEXT_MUTED);
            cfBadge.setBackground(box(BG_ELEVATED, 999, STROKE_SUBTLE));
            installBar.setVisibility(View.GONE);
        }

        int toolCount = service != null
                ? service.getTotalToolCount()
                : (OceanMcpHostService.BUILTIN_TOOL_COUNT + ProviderTemplateRegistry.listConnectedTools(this).size());

        if (service == null || !service.isRunning()) {
            if (installing) {
                statusDot.setBackground(box(ACCENT_AMBER, 999, 0));
                statusText.setText(service.getInstallStage());
            } else {
                statusDot.setBackground(box(0xFF64748B, 999, 0));
                statusText.setText("Stopped");
            }
            urlText.setText("HTTPS URL  —");
            tokenText.setText("Bearer     —");
            reqCountText.setText("0 reqs · " + toolCount + " tools");
            if (service != null) {
                StringBuilder sb = new StringBuilder();
                for (String line : service.getRecentLogs()) sb.append(line).append('\n');
                if (sb.length() > 0) logText.setText(sb.toString().trim());
            }
            return;
        }
        String st = service.getTunnelStatus();
        boolean isLive = st.toLowerCase().contains("live") || st.toLowerCase().contains("connected") || !service.getPublicUrl().isEmpty();
        statusDot.setBackground(box(isLive ? ACCENT_MINT : ACCENT_AMBER, 999, 0));
        statusText.setText(st);
        reqCountText.setText(service.getRequestCount() + " reqs · " + toolCount + " tools");
        urlText.setText("MCP URL    " + activeUrl());
        String tok = service.getBearerToken();
        tokenText.setText("Bearer     " + (tok.length() > 10 ? tok.substring(0, 6) + "…" + tok.substring(tok.length() - 4) : tok));
        StringBuilder sb = new StringBuilder();
        for (String line : service.getRecentLogs()) sb.append(line).append('\n');
        logText.setText(sb.length() == 0 ? "$ listening for MCP JSON-RPC requests…" : sb.toString().trim());
    }

    private void copy(String label, String value) {
        if (value == null || value.isEmpty()) {
            Toast.makeText(this, "Start server first", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, value));
        Toast.makeText(this, label + " copied", Toast.LENGTH_SHORT).show();
    }

    private EditText darkInput(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF56656E);
        e.setTextColor(TEXT_PRIMARY);
        e.setSingleLine(true);
        e.setTextSize(12f);
        e.setTypeface(Typeface.MONOSPACE);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        e.setBackground(box(BG_CONSOLE, 10, STROKE_SUBTLE));
        return e;
    }

    private LinearLayout cardBox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(14), dp(14), dp(14), dp(14));
        l.setBackground(box(BG_CARD, 16, STROKE_SUBTLE));
        return l;
    }

    private Button primaryBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14f);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(box(ACCENT_MINT, 14, 0));
        b.setTextColor(TEXT_ON_MINT);
        return b;
    }

    private Button chipBtn(String text, boolean active, int textTint) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setBackground(box(active ? ACCENT_MINT_BG : BG_ELEVATED, 12, active ? ACCENT_MINT : STROKE_SUBTLE));
        b.setTextColor(active ? ACCENT_MINT : (textTint != 0 ? textTint : TEXT_PRIMARY));
        return b;
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(10f);
        t.setLetterSpacing(0.10f);
        t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(TEXT_MUTED);
        return t;
    }

    private TextView label(String text, float sizeSp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable box(int fill, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private LinearLayout space(int hDp) {
        LinearLayout v = new LinearLayout(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(hDp)));
        return v;
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
