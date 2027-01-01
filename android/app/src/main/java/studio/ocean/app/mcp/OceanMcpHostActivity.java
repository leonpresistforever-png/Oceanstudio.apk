package studio.ocean.app.mcp;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import studio.ocean.app.library.OceanLibraryActivity;
import studio.ocean.app.render.OceanViewportActivity;

/**
 * One-tap UI to expose Ocean Terminal, Asset Library, Flare VFX tools, and
 * live 2D/3D Viewport over an online Cloudflare HTTPS MCP URL for external AIs.
 */
public final class OceanMcpHostActivity extends AppCompatActivity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private OceanMcpHostService service;
    private boolean bound;

    private TextView statusText, urlText, tokenText, logText, reqCountText;
    private EditText relayUrlInput, namedTokenInput;
    private RadioButton modeBatch, modeSession, modeSingle;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            updateUi();
            ui.postDelayed(this, 1000);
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
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFFF8F8F6);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(28));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        Button back = btn("Back", false);
        back.setOnClickListener(v -> finish());
        header.addView(back);
        TextView title = new TextView(this);
        title.setText("Remote MCP Server");
        title.setTextSize(19f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(0xFF181818);
        title.setPadding(dp(12), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(header);

        TextView desc = label("One-tap HTTPS MCP URL via Cloudflare Tunnel (cloudflared) exposing Ocean Terminal, batch execution, Ocean Flare 2D/3D baking, Asset Library, and live Viewport screenshots to Gemini, ChatGPT, or Claude.", 13f, 0xFF5F6368);
        desc.setPadding(0, dp(10), 0, dp(12));
        root.addView(desc);

        // Status Card
        LinearLayout card = cardBox();
        statusText = label("Stopped", 15f, 0xFF181818);
        statusText.setTypeface(null, Typeface.BOLD);
        reqCountText = label("Requests: 0 · 16 MCP tools ready", 12f, 0xFF6F7175);
        urlText = label("HTTPS URL: —", 13f, 0xFF181818);
        urlText.setTypeface(Typeface.MONOSPACE);
        tokenText = label("Bearer Token: —", 12f, 0xFF4B5563);
        tokenText.setTypeface(Typeface.MONOSPACE);
        card.addView(statusText);
        card.addView(reqCountText);
        card.addView(space(8));
        card.addView(urlText);
        card.addView(space(4));
        card.addView(tokenText);
        root.addView(card);
        root.addView(space(10));

        // Approval Mode
        LinearLayout modeCard = cardBox();
        modeCard.addView(label("Approval Mode (Batch avoids per-command prompts)", 13f, 0xFF181818));
        RadioGroup rg = new RadioGroup(this);
        modeBatch = new RadioButton(this);
        modeBatch.setText("Batch Approved (one approval for multi-command runs)");
        modeBatch.setChecked(true);
        modeSession = new RadioButton(this);
        modeSession.setText("Full Session Approved");
        modeSingle = new RadioButton(this);
        modeSingle.setText("Per-Command Only (blocks batch exec)");
        rg.addView(modeBatch);
        rg.addView(modeSession);
        rg.addView(modeSingle);
        modeCard.addView(rg);
        root.addView(modeCard);
        root.addView(space(10));

        // Cloudflare Worker MCP Relay (Recommended)
        LinearLayout cfCard = cardBox();
        cfCard.addView(label("Cloudflare MCP Relay Worker URL", 13f, 0xFF181818));
        cfCard.addView(label("Deploy cloudflare-mcp-relay/ to your Cloudflare account and paste its https://...workers.dev URL for instant zero-NAT HTTPS MCP. Leave blank to use local cloudflared Quick Tunnel.", 11f, 0xFF6F7175));
        relayUrlInput = new EditText(this);
        relayUrlInput.setHint("https://ocean-mcp-relay.<account>.workers.dev");
        relayUrlInput.setSingleLine(true);
        relayUrlInput.setTextSize(13f);
        String savedRelay = getSharedPreferences("ocean_mcp_host", MODE_PRIVATE).getString("relay_url", "");
        relayUrlInput.setText(savedRelay);
        cfCard.addView(relayUrlInput);
        cfCard.addView(space(6));
        cfCard.addView(label("Or cloudflared Named Tunnel Token (Optional)", 12f, 0xFF4B5563));
        namedTokenInput = new EditText(this);
        namedTokenInput.setHint("Leave blank for Relay or *.trycloudflare.com Quick Tunnel");
        namedTokenInput.setSingleLine(true);
        namedTokenInput.setTextSize(12f);
        cfCard.addView(namedTokenInput);
        root.addView(cfCard);
        root.addView(space(12));

        // Primary actions
        Button startHttps = btn("One-Tap Activate MCP Server (Cloudflare)", true);
        startHttps.setOnClickListener(v -> startServer(true));
        root.addView(startHttps, new LinearLayout.LayoutParams(-1, dp(46)));
        root.addView(space(8));

        LinearLayout row = new LinearLayout(this);
        Button startLocal = btn("Local Only", false);
        startLocal.setOnClickListener(v -> startServer(false));
        Button stopBtn = btn("Stop & Revoke", false);
        stopBtn.setOnClickListener(v -> {
            if (service != null) service.stopHost();
            updateUi();
        });
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(42), 1f);
        half.rightMargin = dp(6);
        row.addView(startLocal, half);
        row.addView(stopBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        root.addView(row);
        root.addView(space(10));

        // Copy buttons
        LinearLayout copyRow = new LinearLayout(this);
        Button copyUrl = btn("Copy URL", false);
        copyUrl.setOnClickListener(v -> copy("Ocean MCP URL", activeUrl()));
        Button copyTok = btn("Copy Token", false);
        copyTok.setOnClickListener(v -> copy("Ocean MCP Token", service == null ? "" : service.getBearerToken()));
        Button copyCfg = btn("Copy JSON", false);
        copyCfg.setOnClickListener(v -> copy("Ocean MCP Config", service == null ? "{}" : service.buildClientConfigJson()));
        LinearLayout.LayoutParams third = new LinearLayout.LayoutParams(0, dp(38), 1f);
        third.rightMargin = dp(6);
        copyRow.addView(copyUrl, third);
        copyRow.addView(copyTok, third);
        copyRow.addView(copyCfg, new LinearLayout.LayoutParams(0, dp(38), 1f));
        root.addView(copyRow);
        root.addView(space(10));

        // Shortcuts to Library & Viewport
        LinearLayout jumpRow = new LinearLayout(this);
        Button openLib = btn("Open Asset Library", false);
        openLib.setOnClickListener(v -> startActivity(new Intent(this, OceanLibraryActivity.class)));
        Button openVp = btn("Open Viewport", false);
        openVp.setOnClickListener(v -> startActivity(new Intent(this, OceanViewportActivity.class)));
        jumpRow.addView(openLib, half);
        jumpRow.addView(openVp, new LinearLayout.LayoutParams(0, dp(42), 1f));
        root.addView(jumpRow);
        root.addView(space(12));

        // Activity log
        LinearLayout logCard = cardBox();
        logCard.addView(label("Live MCP Activity", 13f, 0xFF181818));
        logText = label("Waiting to start…", 11f, 0xFF4B5563);
        logText.setTypeface(Typeface.MONOSPACE);
        logCard.addView(logText);
        root.addView(logCard);

        scroll.addView(root);
        setContentView(scroll);

        Intent svc = new Intent(this, OceanMcpHostService.class);
        bindService(svc, conn, Context.BIND_AUTO_CREATE);
    }

    @Override protected void onResume() { super.onResume(); ui.post(refresh); }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onDestroy() {
        ui.removeCallbacks(refresh);
        if (bound) { unbindService(conn); bound = false; }
        super.onDestroy();
    }

    private String selectedMode() {
        if (modeSingle.isChecked()) return "per-command";
        if (modeSession.isChecked()) return "full-session";
        return "batch-approved";
    }

    private void startServer(boolean withTunnel) {
        String relayUrl = withTunnel ? relayUrlInput.getText().toString().trim() : "";
        if (withTunnel) {
            getSharedPreferences("ocean_mcp_host", MODE_PRIVATE).edit().putString("relay_url", relayUrl).apply();
        }
        String namedToken = namedTokenInput.getText().toString();
        String mode = selectedMode();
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

    private void updateUi() {
        if (service == null || !service.isRunning()) {
            statusText.setText("Stopped");
            urlText.setText("HTTPS URL: —");
            tokenText.setText("Bearer Token: —");
            reqCountText.setText("Requests: 0 · 16 MCP tools ready");
            return;
        }
        statusText.setText(service.getTunnelStatus());
        reqCountText.setText("Requests: " + service.getRequestCount() + " · Mode: " + service.getApprovalMode() + " · 16 tools");
        urlText.setText("MCP URL: " + activeUrl());
        String tok = service.getBearerToken();
        tokenText.setText("Bearer: " + (tok.length() > 10 ? tok.substring(0, 6) + "…" + tok.substring(tok.length() - 4) : tok));
        StringBuilder sb = new StringBuilder();
        for (String line : service.getRecentLogs()) sb.append(line).append('\n');
        logText.setText(sb.length() == 0 ? "Listening…" : sb.toString().trim());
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

    private LinearLayout cardBox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0xFFE5E5E0);
        l.setBackground(bg);
        return l;
    }

    private Button btn(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(primary ? 0xFF181818 : 0xFFEEEEEA);
        b.setBackground(bg);
        b.setTextColor(primary ? 0xFFFFFFFF : 0xFF181818);
        return b;
    }

    private TextView label(String text, float sizeSp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        return t;
    }

    private LinearLayout space(int hDp) {
        LinearLayout v = new LinearLayout(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(hDp)));
        return v;
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
