package studio.ocean.app.providers;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.app.Dialog;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import studio.ocean.app.OceanModal;
import studio.ocean.app.browser.storage.BrowserCookieVaultStore;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import studio.ocean.app.OceanAgentRunner;
import studio.ocean.app.OceanByokManager;
import studio.ocean.app.R;
import studio.ocean.app.mcp.OceanMcpHostService;
import studio.ocean.app.providers.auth.AuthErrorNormalizer;
import studio.ocean.app.providers.auth.AuthOrchestrator;
import studio.ocean.app.providers.auth.AuthPreflight;
import studio.ocean.app.providers.auth.OceanAuthJsonStore;
import studio.ocean.app.providers.auth.SessionCookieFallback;
import studio.ocean.app.providers.cli.AntigravityCliAdapter;
import studio.ocean.app.providers.cli.ClaudeCodeCliAdapter;
import studio.ocean.app.providers.cli.CodexCliAdapter;
import studio.ocean.app.providers.cli.KimiCliAdapter;
import studio.ocean.app.providers.cli.OfficialCliAdapter;
import studio.ocean.app.providers.model.AuthStrategy;
import studio.ocean.app.providers.model.ConnectionStatus;
import studio.ocean.app.providers.model.ModelDescriptor;
import studio.ocean.app.providers.model.ProviderConnection;
import studio.ocean.app.providers.model.ProviderDescriptor;
import studio.ocean.app.providers.model.QuotaSnapshot;
import studio.ocean.app.providers.state.CredentialVault;
import studio.ocean.app.providers.state.ModelCatalogService;
import studio.ocean.app.providers.state.ProviderConnectionStore;
import studio.ocean.app.providers.state.QuotaService;
import studio.ocean.app.providers.gateway.OceanGatewayManager;

/**
 * OceanStudio Provider Hub:
 * Unified multi-strategy management for subscription accounts, official CLI bridges,
 * direct API keys, and local runtimes.
 *
 * Implements compact monochrome UI/UX, non-deceptive quota inspection, and strict preflight validation.
 */
public final class ProvidersConnectActivity extends AppCompatActivity {

    public static final String EXTRA_PREFILL_SAVED_SESSION_ID = "ocean_prefill_saved_session_id";

    public enum FilterCategory {
        ALL("All"),
        CONNECTED("Connected"),
        DIRECT_CONNECT("Direct Connect"),
        CLI_SUBSCRIPTION("CLI Bridge"),
        API_KEY("API Key");

        public final String label;
        FilterCategory(String label) { this.label = label; }
    }

    public enum SortMode {
        RECOMMENDED("Recommended"),
        NAME("Name (A-Z)"),
        STATUS("Connection Status");

        public final String label;
        SortMode(String label) { this.label = label; }
    }

    private OceanByokManager byokManager;
    private OceanAgentRunner agentRunner;
    private ProviderConnectionStore connectionStore;
    private CredentialVault credentialVault;
    private QuotaService quotaService;
    private ModelCatalogService modelCatalogService;
    private AuthOrchestrator authOrchestrator;
    private ActivityResultLauncher<Intent> authBrowserLauncher;
    private ActivityResultLauncher<Intent> oauthBrowserLauncher;
    @Nullable private java.util.function.Consumer<String> pendingOAuthCallback;

    // CLI Adapters
    private AntigravityCliAdapter antigravityCli;
    private KimiCliAdapter kimiCli;
    private ClaudeCodeCliAdapter claudeCli;
    private CodexCliAdapter codexCli;

    // UI state
    private FilterCategory activeFilter = FilterCategory.ALL;
    private SortMode currentSort = SortMode.RECOMMENDED;
    private String searchQuery = "";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_providers_connect);

        byokManager = new OceanByokManager(this);
        agentRunner = new OceanAgentRunner(this);
        connectionStore = new ProviderConnectionStore(this);
        credentialVault = new CredentialVault(this);
        quotaService = new QuotaService();
        modelCatalogService = new ModelCatalogService();
        authOrchestrator = new AuthOrchestrator(this);
        authBrowserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    renderProviders();
                    OceanMcpHostService.notifyToolsChanged();
                });
        oauthBrowserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    java.util.function.Consumer<String> cb = pendingOAuthCallback;
                    pendingOAuthCallback = null;
                    if (result.getResultCode() == RESULT_OK && result.getData() != null && cb != null) {
                        String url = result.getData().getStringExtra(
                                studio.ocean.app.browser.BrowserActivity.EXTRA_OAUTH_CALLBACK_URL);
                        if (url != null && !url.trim().isEmpty()) {
                            cb.accept(url.trim());
                        }
                    }
                });

        // Target application dedicated tools prefix (/data/data/studio.ocean.app/files/usr/bin)
        File toolsDir = new File(getFilesDir(), "usr/bin");
        antigravityCli = new AntigravityCliAdapter(toolsDir);
        kimiCli = new KimiCliAdapter(toolsDir);
        claudeCli = new ClaudeCodeCliAdapter(toolsDir);
        codexCli = new CodexCliAdapter(toolsDir);

        seedFromLegacyByokIfNeeded();

        initHeaderActions();
        renderFilterPills();
        renderProviders();

        handleIncomingOAuthIntent(getIntent());
        handleSavedSessionPrefillIntent(getIntent());
    }

    private void seedFromLegacyByokIfNeeded() {
        if (!connectionStore.listAll().isEmpty()) return;
        if (byokManager == null || !byokManager.hasApiKey()) return;

        String raw = byokManager.getProvider();
        String providerId;
        if (OceanByokManager.PROVIDER_GOOGLE.equals(raw)) providerId = ProviderRegistry.ID_GOOGLE;
        else if (OceanByokManager.PROVIDER_ANTHROPIC.equals(raw)) providerId = ProviderRegistry.ID_ANTHROPIC;
        else if (OceanByokManager.PROVIDER_OPENAI.equals(raw)) providerId = ProviderRegistry.ID_OPENAI;
        else providerId = ProviderRegistry.ID_CUSTOM;

        String apiKey = byokManager.getApiKey();
        String model = byokManager.getModel();
        String baseUrl = byokManager.getBaseUrl();
        String ref = credentialVault.store(apiKey);

        ProviderConnection seed = new ProviderConnection(
                UUID.randomUUID().toString(),
                providerId,
                maskKey(apiKey),
                AuthStrategy.API_KEY,
                ConnectionStatus.CONNECTED,
                baseUrl,
                model,
                ref,
                null,
                null,
                null,
                QuotaSnapshot.unknown("Pay-as-you-go API", "byok-migration"),
                null,
                System.currentTimeMillis()
        );
        connectionStore.save(seed);
    }

    private void initHeaderActions() {
        findViewById(R.id.providers_back).setOnClickListener(v -> finish());

        LinearLayout searchContainer = findViewById(R.id.providers_search_container);
        EditText searchInput = findViewById(R.id.providers_search_input);
        ImageButton searchClear = findViewById(R.id.providers_search_clear);
        ImageButton searchBtn = findViewById(R.id.providers_search_btn);
        ImageButton sortBtn = findViewById(R.id.providers_sort_btn);
        Button resetFilterBtn = findViewById(R.id.providers_reset_filter_btn);

        searchBtn.setOnClickListener(v -> {
            if (searchContainer.getVisibility() == View.VISIBLE) {
                searchContainer.setVisibility(View.GONE);
                searchQuery = "";
                searchInput.setText("");
                renderProviders();
            } else {
                searchContainer.setVisibility(View.VISIBLE);
                searchInput.requestFocus();
            }
        });

        searchClear.setOnClickListener(v -> {
            searchInput.setText("");
            searchQuery = "";
            renderProviders();
        });

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                searchQuery = s != null ? s.toString().trim() : "";
                renderProviders();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        sortBtn.setOnClickListener(v -> showSortDialog());

        resetFilterBtn.setOnClickListener(v -> {
            activeFilter = FilterCategory.ALL;
            searchQuery = "";
            searchInput.setText("");
            searchContainer.setVisibility(View.GONE);
            renderFilterPills();
            renderProviders();
        });
    }

    private void showSortDialog() {
        SortMode[] modes = SortMode.values();
        float density = getResources().getDisplayMetrics().density;
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        Dialog[] dialogHolder = new Dialog[1];
        for (SortMode mode : modes) {
            boolean isSelected = (mode == currentSort);
            TextView item = new TextView(this);
            item.setText((isSelected ? "● " : "○ ") + mode.label);
            item.setTextSize(14f);
            item.setTypeface(null, isSelected ? Typeface.BOLD : Typeface.NORMAL);
            item.setTextColor(isSelected ? getColor(R.color.ocean_paper) : getColor(R.color.ocean_ink));
            item.setBackgroundResource(isSelected ? R.drawable.model_chip_background_selected : R.drawable.settings_row_background);
            int pad = (int) (12 * density);
            item.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (6 * density);
            item.setLayoutParams(lp);

            item.setOnClickListener(v -> {
                currentSort = mode;
                if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                renderProviders();
            });
            list.addView(item);
        }

        dialogHolder[0] = OceanModal.create(this)
                .setTitle("Sort Providers")
                .setExplanation("Choose how providers are ordered in the catalog.")
                .setCustomView(list)
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void renderFilterPills() {
        LinearLayout container = findViewById(R.id.providers_filters_container);
        container.removeAllViews();
        float density = getResources().getDisplayMetrics().density;

        for (FilterCategory category : FilterCategory.values()) {
            TextView pill = new TextView(this);
            pill.setText(category.label);
            pill.setTextSize(13f);
            pill.setGravity(Gravity.CENTER);
            int padH = (int) (14 * density);
            int padV = (int) (6 * density);
            pill.setPadding(padH, padV, padH, padV);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, (int) (32 * density));
            lp.setMarginEnd((int) (8 * density));
            pill.setLayoutParams(lp);

            boolean isActive = category == activeFilter;
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.RECTANGLE);
            gd.setCornerRadius(16 * density);
            if (isActive) {
                gd.setColor(getColor(R.color.ocean_ink));
                pill.setTextColor(getColor(R.color.ocean_background));
            } else {
                gd.setColor(getColor(R.color.ocean_surface_2));
                gd.setStroke((int) (1 * density), getColor(R.color.ocean_border));
                pill.setTextColor(getColor(R.color.ocean_ink));
            }
            pill.setBackground(gd);

            pill.setOnClickListener(v -> {
                activeFilter = category;
                renderFilterPills();
                renderProviders();
            });

            container.addView(pill);
        }
    }

    private void renderProviders() {
        LinearLayout list = findViewById(R.id.providers_list);
        LinearLayout emptyState = findViewById(R.id.providers_empty_state);
        list.removeAllViews();
        float density = getResources().getDisplayMetrics().density;

        List<ProviderDescriptor> filtered = new ArrayList<>();
        String queryLower = searchQuery.toLowerCase();

        List<ProviderDescriptor> allDescriptors = new ArrayList<>(ProviderRegistry.all());
        for (ProviderTemplateRegistry.Template custom : ProviderTemplateRegistry.loadCustom(this)) {
            allDescriptors.add(ProviderTemplateRegistry.descriptorForCustom(custom, R.drawable.ic_connections));
        }

        for (ProviderDescriptor desc : allDescriptors) {
            if (ProviderRegistry.ID_LOCAL.equals(desc.id)) continue;
            List<ProviderConnection> conns = connectionStore.listByProvider(desc.id);
            boolean isConnected = !conns.isEmpty() && conns.get(0).status == ConnectionStatus.CONNECTED;

            // Apply filter category
            if (activeFilter == FilterCategory.CONNECTED && !isConnected) continue;
            if (activeFilter == FilterCategory.DIRECT_CONNECT && !desc.supports(AuthStrategy.GATEWAY) && !desc.supports(AuthStrategy.DIRECT_OAUTH) && !desc.supports(AuthStrategy.OFFICIAL_OAUTH) && !desc.supports(AuthStrategy.DEVICE_CODE)) continue;
            if (activeFilter == FilterCategory.CLI_SUBSCRIPTION && !desc.supports(AuthStrategy.OFFICIAL_CLI)) continue;
            if (activeFilter == FilterCategory.API_KEY && !desc.supports(AuthStrategy.API_KEY)) continue;

            // Apply search query
            if (!queryLower.isEmpty()) {
                boolean matchesTitle = desc.title.toLowerCase().contains(queryLower);
                boolean matchesSubtitle = desc.subtitle.toLowerCase().contains(queryLower);
                boolean matchesModel = desc.defaultModel != null && desc.defaultModel.toLowerCase().contains(queryLower);
                if (!matchesTitle && !matchesSubtitle && !matchesModel) continue;
            }

            filtered.add(desc);
        }

        // Apply sorting
        if (currentSort == SortMode.NAME) {
            Collections.sort(filtered, (a, b) -> a.title.compareToIgnoreCase(b.title));
        } else if (currentSort == SortMode.STATUS) {
            Collections.sort(filtered, (a, b) -> {
                boolean aConn = !connectionStore.listByProvider(a.id).isEmpty();
                boolean bConn = !connectionStore.listByProvider(b.id).isEmpty();
                if (aConn == bConn) return a.title.compareToIgnoreCase(b.title);
                return aConn ? -1 : 1;
            });
        }

        TextView titleView = findViewById(R.id.providers_title);
        TextView introView = findViewById(R.id.providers_intro);
        if (titleView != null) {
            if (activeFilter != FilterCategory.ALL || !searchQuery.isEmpty()) {
                titleView.setText("Providers (" + filtered.size() + ")");
            } else {
                titleView.setText(R.string.providers);
            }
        }
        if (introView != null) {
            if (activeFilter != FilterCategory.ALL || !searchQuery.isEmpty()) {
                introView.setText("Showing " + filtered.size() + " matching provider" + (filtered.size() == 1 ? "" : "s"));
            } else {
                introView.setText("Connect accounts via OAuth, built-in WebView login, custom /v1 endpoints, or API keys.");
            }
        }

        if (filtered.isEmpty()) {
            emptyState.setVisibility(View.VISIBLE);
            list.setVisibility(View.GONE);
            return;
        }
        Button gatewayButton = createSecondaryButton("Install & Start Ocean Gateway", density);
        gatewayButton.setOnClickListener(v -> showGatewayFlow(null));
        list.addView(gatewayButton);

        Button customConnButton = createPrimaryButton("+ Add Custom Connection", density);
        customConnButton.setOnClickListener(v -> showAddCustomConnectionDialog());
        list.addView(customConnButton);

        emptyState.setVisibility(View.GONE);
        list.setVisibility(View.VISIBLE);

        for (int i = 0; i < filtered.size(); i++) {
            ProviderDescriptor desc = filtered.get(i);
            list.addView(buildProviderRow(desc, density));

            if (i < filtered.size() - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(getColor(R.color.ocean_border));
                LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, (int) (1 * density));
                dLp.setMarginStart((int) (52 * density));
                list.addView(divider, dLp);
            }
        }
    }

    private View buildProviderRow(ProviderDescriptor desc, float density) {
        List<ProviderConnection> connections = connectionStore.listByProvider(desc.id);
        ProviderConnection activeConn = connections.isEmpty() ? null : connections.get(0);
        boolean isConnected = activeConn != null && activeConn.status == ConnectionStatus.CONNECTED;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int padH = (int) (8 * density);
        int padV = (int) (12 * density);
        row.setPadding(padH, padV, padH, padV);
        row.setBackgroundResource(android.R.drawable.list_selector_background);
        row.setMinimumHeight((int) (56 * density));

        // Monochrome icon container
        FrameLayout iconFrame = new FrameLayout(this);
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setShape(GradientDrawable.RECTANGLE);
        iconBg.setCornerRadius(8 * density);
        iconBg.setColor(getColor(R.color.ocean_surface_2));
        iconFrame.setBackground(iconBg);
        int frameSize = (int) (40 * density);
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(frameSize, frameSize);
        fLp.setMarginEnd((int) (12 * density));
        iconFrame.setLayoutParams(fLp);

        ImageView icon = new ImageView(this);
        icon.setImageResource(desc.iconRes);
        icon.setColorFilter(getColor(R.color.ocean_ink));
        FrameLayout.LayoutParams iLp = new FrameLayout.LayoutParams((int) (22 * density), (int) (22 * density));
        iLp.gravity = Gravity.CENTER;
        iconFrame.addView(icon, iLp);
        row.addView(iconFrame);

        // Center content
        LinearLayout details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        details.setLayoutParams(dLp);

        // Top line: Name + Status badge
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(desc.title);
        title.setTextColor(getColor(R.color.ocean_ink));
        title.setTextSize(15f);
        title.setTypeface(null, Typeface.BOLD);
        titleRow.addView(title);

        View badge = createStatusBadge(desc, activeConn, density);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.setMarginStart((int) (8 * density));
        titleRow.addView(badge, bLp);
        details.addView(titleRow);

        // Middle line: Strategy + Subtitle
        TextView subtitle = new TextView(this);
        String strategyTag = activeConn != null ? activeConn.strategy.displayName : defaultStrategyLabel(desc);
        subtitle.setText(strategyTag + " · " + desc.subtitle);
        subtitle.setTextColor(getColor(R.color.ocean_muted));
        subtitle.setTextSize(12f);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subtitle.setPadding(0, (int) (2 * density), 0, 0);
        details.addView(subtitle);

        // Bottom line: Quota + exposed MCP tools indicator
        TextView quotaView = new TextView(this);
        if (isConnected) {
            QuotaSnapshot qs = activeConn.quota != null ? activeConn.quota : quotaService.inspect(activeConn);
            ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(this, desc.id);
            int toolCount = tmpl != null ? tmpl.toolsManifest.size() : 0;
            String toolsSuffix = toolCount > 0 ? "  ·  " + toolCount + " MCP tool" + (toolCount == 1 ? "" : "s") : "";
            quotaView.setText(qs.formatSummary() + toolsSuffix);
        } else {
            quotaView.setText("Not connected · Tap to setup");
        }
        quotaView.setTextColor(getColor(R.color.ocean_ink_55));
        quotaView.setTextSize(11f);
        quotaView.setPadding(0, (int) (2 * density), 0, 0);
        details.addView(quotaView);

        row.addView(details);

        // Chevron
        ImageView chevron = new ImageView(this);
        chevron.setImageResource(R.drawable.ic_chevron);
        chevron.setColorFilter(getColor(R.color.ocean_muted));
        int cSize = (int) (20 * density);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(cSize, cSize);
        cLp.setMarginStart((int) (8 * density));
        row.addView(chevron, cLp);

        row.setOnClickListener(v -> showProviderBottomSheet(desc));
        return row;
    }

    private View createStatusBadge(ProviderDescriptor desc, ProviderConnection conn, float density) {
        TextView badge = new TextView(this);
        badge.setTextSize(9f);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        int padH = (int) (6 * density);
        int padV = (int) (2 * density);
        badge.setPadding(padH, padV, padH, padV);

        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(4 * density);

        if (conn != null && conn.status == ConnectionStatus.CONNECTED) {
            badge.setText("CONNECTED");
            badge.setTextColor(getColor(R.color.ocean_paper));
            gd.setColor(getColor(R.color.ocean_ink));
        } else if (conn != null && conn.status == ConnectionStatus.VERIFYING) {
            badge.setText("VERIFYING");
            badge.setTextColor(getColor(R.color.ocean_paper));
            gd.setColor(0xFF2563EB);
        } else if (conn != null && (conn.status == ConnectionStatus.REAUTH_REQUIRED || conn.status == ConnectionStatus.NEEDS_REAUTH)) {
            badge.setText("RE-AUTH");
            badge.setTextColor(getColor(R.color.ocean_paper));
            gd.setColor(getColor(R.color.ocean_error));
        } else if (conn != null && conn.status == ConnectionStatus.RATE_LIMITED) {
            badge.setText("RATE LIMITED");
            badge.setTextColor(getColor(R.color.ocean_paper));
            gd.setColor(0xFFD97706);
        } else if (conn != null && conn.status == ConnectionStatus.CONFIG_ERROR) {
            badge.setText("CONFIG ERROR");
            badge.setTextColor(getColor(R.color.ocean_paper));
            gd.setColor(getColor(R.color.ocean_error));
        } else if (conn != null && conn.status == ConnectionStatus.ERROR) {
            badge.setText("ERROR");
            badge.setTextColor(getColor(R.color.ocean_paper));
            gd.setColor(getColor(R.color.ocean_error));
        } else if (conn != null && conn.status == ConnectionStatus.OFFLINE) {
            badge.setText("OFFLINE");
            badge.setTextColor(getColor(R.color.ocean_muted));
            gd.setColor(getColor(R.color.ocean_surface_2));
            gd.setStroke((int) (1 * density), getColor(R.color.ocean_border));
        } else {
            // Unconfigured or disconnected - never display OFFLINE merely because not configured
            OfficialCliAdapter adapter = desc != null && !desc.supports(AuthStrategy.GATEWAY) ? resolveCliAdapter(desc.id) : null;
            if (adapter != null) {
                if (!adapter.isInstalled()) {
                    badge.setText("NOT INSTALLED");
                } else if (!adapter.isSessionAuthenticated()) {
                    badge.setText("NEEDS LOGIN");
                } else {
                    badge.setText("NOT CONNECTED");
                }
            } else {
                badge.setText("NOT CONNECTED");
            }
            badge.setTextColor(getColor(R.color.ocean_muted));
            gd.setColor(getColor(R.color.ocean_surface_2));
            gd.setStroke((int) (1 * density), getColor(R.color.ocean_border));
        }
        badge.setBackground(gd);
        return badge;
    }

    private String defaultStrategyLabel(ProviderDescriptor desc) {
        if (desc.supports(AuthStrategy.GATEWAY)) return "Browser Connect";
        if (desc.supports(AuthStrategy.OFFICIAL_CLI)) return "CLI Bridge";
        if (desc.supports(AuthStrategy.LOCAL)) return "Local Runtime";
        return "API Key";
    }

    // ==========================================
    // Bottom Sheet: Provider Detail & Actions
    // ==========================================

    private void showProviderBottomSheet(ProviderDescriptor desc) {
        float density = getResources().getDisplayMetrics().density;
        List<ProviderConnection> connections = connectionStore.listByProvider(desc.id);
        ProviderConnection activeConn = connections.isEmpty() ? null : connections.get(0);
        boolean isConnected = activeConn != null && activeConn.status == ConnectionStatus.CONNECTED;

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackgroundResource(R.drawable.bottom_sheet_background);
        int pad = (int) (20 * density);
        sheet.setPadding(pad, (int) (10 * density), pad, (int) (28 * density));

        // Drag handle
        View handle = new View(this);
        handle.setBackgroundResource(R.drawable.bottom_sheet_handle);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams((int) (36 * density), (int) (4 * density));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = (int) (16 * density);
        sheet.addView(handle, hLp);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageResource(desc.iconRes);
        icon.setColorFilter(getColor(R.color.ocean_ink));
        header.addView(icon, new LinearLayout.LayoutParams((int) (28 * density), (int) (28 * density)));

        TextView title = new TextView(this);
        title.setText(desc.title);
        title.setTextColor(getColor(R.color.ocean_ink));
        title.setTextSize(18f);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding((int) (10 * density), 0, (int) (8 * density), 0);
        header.addView(title);

        header.addView(createStatusBadge(desc, activeConn, density));
        sheet.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText(desc.subtitle);
        subtitle.setTextColor(getColor(R.color.ocean_muted));
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, (int) (4 * density), 0, (int) (16 * density));
        sheet.addView(subtitle);

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(sheet);

        ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.find(this, desc.id);

        if (tmpl != null && !tmpl.authNote.isEmpty()) {
            TextView note = new TextView(this);
            note.setText(tmpl.authNote);
            note.setTextColor(getColor(R.color.ocean_muted));
            note.setTextSize(11.5f);
            note.setBackgroundResource(R.drawable.auth_field_background);
            int np = (int) (10 * density);
            note.setPadding(np, np, np, np);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.bottomMargin = (int) (12 * density);
            sheet.addView(note, nlp);
        }

        if (isConnected) {
            // Active connection details
            sheet.addView(buildConnectionInfoBlock(desc, activeConn, density));
            sheet.addView(buildQuotaBlock(activeConn, density));
            if (tmpl != null && !tmpl.toolsManifest.isEmpty()) {
                sheet.addView(buildToolsBlock(tmpl, activeConn, density));
            }
            sheet.addView(buildModelsBlock(desc, activeConn, density));

            // Actions
            Button testBtn = createPrimaryButton("Test & Verify Connection", density);
            testBtn.setOnClickListener(v -> testConnection(desc, activeConn));
            sheet.addView(testBtn);

            if (activeConn.strategy == AuthStrategy.GATEWAY) {
                Button refreshQuota = createSecondaryButton("Refresh Account Quota", density);
                refreshQuota.setOnClickListener(v -> new Thread(() -> {
                    try {
                        OceanGatewayManager.get(this).refreshQuota(activeConn);
                        runOnUiThread(() -> { dialog.dismiss(); showProviderBottomSheet(desc); });
                    } catch (Exception error) { runOnUiThread(() -> Toast.makeText(this, error.getMessage(), Toast.LENGTH_LONG).show()); }
                }, "ocean-gateway-quota").start());
                sheet.addView(refreshQuota);
            }

            if (tmpl != null && !tmpl.mcpEndpoint.isEmpty()) {
                Button mcpBtn = createSecondaryButton("Open Official Remote MCP (" + tmpl.name + ")", density);
                mcpBtn.setOnClickListener(v -> { dialog.dismiss(); openOfficialMcp(tmpl); });
                sheet.addView(mcpBtn);
            }

            Button editBtn = createSecondaryButton("Configure Settings", density);
            editBtn.setOnClickListener(v -> {
                dialog.dismiss();
                if (activeConn.strategy == AuthStrategy.API_KEY) {
                    showApiKeyDialog(desc, activeConn);
                } else {
                    Toast.makeText(this, "Managed by official account / WebView session / CLI bridge", Toast.LENGTH_SHORT).show();
                }
            });
            sheet.addView(editBtn);

            Button disconnectBtn = createSecondaryButton("Disconnect & Erase Credentials", density);
            disconnectBtn.setOnClickListener(v -> {
                dialog.dismiss();
                confirmDisconnect(desc, activeConn);
            });
            sheet.addView(disconnectBtn);

        } else {
            // Connect choices (OAuth / Device Flow / Gateway / Official MCP remain primary)
            TextView chooseLabel = new TextView(this);
            chooseLabel.setText("CHOOSE CONNECTION STRATEGY");
            chooseLabel.setTextColor(getColor(R.color.ocean_muted));
            chooseLabel.setTextSize(11f);
            chooseLabel.setTypeface(null, Typeface.BOLD);
            chooseLabel.setPadding(0, 0, 0, (int) (10 * density));
            sheet.addView(chooseLabel);

            boolean isAntigravity = isAntigravityFamily(desc.id);
            if (isAntigravity) {
                Button directFullBtn = createPrimaryButton("Direct Connect (Full Account OAuth)", density);
                directFullBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    showGatewayFlow(desc);
                });
                sheet.addView(directFullBtn);

                Button agyBtn = createSecondaryButton("Connect via agy CLI Bridge", density);
                agyBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    ProviderDescriptor cliDesc = ProviderRegistry.find(ProviderRegistry.ID_ANTIGRAVITY);
                    connectViaOfficialCli(cliDesc != null ? cliDesc : desc);
                });
                sheet.addView(agyBtn);

                Button geminiBtn = createSecondaryButton("Optional: Gemini API Key (limited quota)", density);
                geminiBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    ProviderDescriptor geminiDesc = ProviderRegistry.find(ProviderRegistry.ID_GOOGLE);
                    showApiKeyDialog(geminiDesc != null ? geminiDesc : desc, null);
                });
                sheet.addView(geminiBtn);
            } else if (ProviderRegistry.ID_ROBLOX.equals(desc.id)) {
                Button rbxQuick = createPrimaryButton("Quick Sign-In with Code (Rustudio Flow)", density);
                rbxQuick.setOnClickListener(v -> { dialog.dismiss(); showRobloxQuickLoginDialog(); });
                sheet.addView(rbxQuick);
            } else if (!tmplIsCustomWebViewOnly(tmpl)) {
                Button directBtn = createPrimaryButton("Direct Connect", density);
                directBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    showDirectConnectFlow(desc);
                });
                sheet.addView(directBtn);
            }

            BrowserCookieVaultStore.SavedEntry savedMatch = !isAntigravity
                    ? BrowserCookieVaultStore.findMatching(this, tmpl, desc.defaultBaseUrl)
                    : null;
            if (savedMatch != null) {
                Button savedBtn = createPrimaryButton("Use Saved Browser Session (" + savedMatch.domain + ")", density);
                savedBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    connectWithSavedBrowserSession(desc, tmpl, savedMatch);
                });
                sheet.addView(savedBtn);
            }

            if (tmpl != null && !tmpl.mcpEndpoint.isEmpty()) {
                Button mcpBtn = createSecondaryButton("Connect Official Remote MCP (OAuth 2.1)", density);
                mcpBtn.setOnClickListener(v -> { dialog.dismiss(); openOfficialMcp(tmpl); });
                sheet.addView(mcpBtn);
            }

            if (tmpl != null && !tmpl.loginUrl.isEmpty() && !tmpl.verifyUrlCookie.isEmpty()) {
                Button webViewBtn = (tmplIsCustomWebViewOnly(tmpl) && savedMatch == null)
                        ? createPrimaryButton("Sign In via Built-In WebView", density)
                        : createSecondaryButton("Sign In via Built-In WebView", density);
                webViewBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    launchBuiltInWebViewAuth(tmpl);
                });
                sheet.addView(webViewBtn);
            }

            if (ProviderRegistry.ID_OPENAI.equals(desc.id)) {
                Button subscription = createSecondaryButton("Connect Codex Subscription via Gateway", density);
                subscription.setOnClickListener(v -> { dialog.dismiss(); showGatewayFlow(desc); });
                sheet.addView(subscription);
            }

            if (!isAntigravity && desc.supports(AuthStrategy.OFFICIAL_CLI)) {
                Button cliBtn = createSecondaryButton("Connect via " + desc.officialCliName + " CLI Bridge", density);
                cliBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    connectViaOfficialCli(desc);
                });
                sheet.addView(cliBtn);
            }

            if (!isAntigravity && desc.supports(AuthStrategy.API_KEY)) {
                Button apiBtn = createSecondaryButton("Connect with API Key", density);
                apiBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    showApiKeyDialog(desc, null);
                });
                sheet.addView(apiBtn);
            }

            if (tmpl != null && (!tmpl.verifyUrlCookie.isEmpty() || !tmpl.verifyUrlBearer.isEmpty())) {
                Button fallbackBtn = createSecondaryButton("Manual Cookie / Token Backup", density);
                fallbackBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    SessionCookieFallback.showDialog(
                            this, desc.id, desc.title,
                            tmpl.loginUrl,
                            tmpl.verifyUrlCookie,
                            () -> {
                                renderProviders();
                                OceanMcpHostService.notifyToolsChanged();
                            });
                });
                sheet.addView(fallbackBtn);
            }
        }

        if (tmpl != null && tmpl.isCustom) {
            Button deleteCustom = createSecondaryButton("Delete Custom Connection", density);
            deleteCustom.setOnClickListener(v -> {
                dialog.dismiss();
                ProviderTemplateRegistry.deleteCustom(this, tmpl.id);
                SessionCookieFallback.revoke(this, tmpl.id);
                renderProviders();
                Toast.makeText(this, "Removed " + tmpl.name, Toast.LENGTH_SHORT).show();
            });
            sheet.addView(deleteCustom);
        }

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setGravity(Gravity.BOTTOM);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowManager.LayoutParams wlp = window.getAttributes();
            wlp.windowAnimations = android.R.style.Animation_InputMethod;
            window.setAttributes(wlp);
        }
        dialog.show();
    }

    private void openOfficialMcp(ProviderTemplateRegistry.Template tmpl) {
        studio.ocean.app.mcp.McpClientManager mgr = studio.ocean.app.mcp.McpClientManager.getInstance(this);
        boolean exists = false;
        for (studio.ocean.app.mcp.McpServerConfig s : mgr.listServers()) {
            if (tmpl.mcpEndpoint.equalsIgnoreCase(s.endpointUrl)) { exists = true; break; }
        }
        if (!exists) {
            studio.ocean.app.mcp.McpServerConfig cfg = new studio.ocean.app.mcp.McpServerConfig(
                    tmpl.name + " Official MCP",
                    studio.ocean.app.mcp.McpTransportType.STREAMABLE_HTTP
            );
            cfg.endpointUrl = tmpl.mcpEndpoint;
            mgr.updateServerInStore(cfg);
        }
        Intent intent = new Intent(this, studio.ocean.app.PluginCenterActivity.class);
        intent.putExtra("hub_section", "mcps");
        startActivity(intent);
        Toast.makeText(this, "Tap Connect on " + tmpl.name + " Official MCP to run OAuth 2.1", Toast.LENGTH_LONG).show();
    }

    private void showRobloxQuickLoginDialog() {
        float density = getResources().getDisplayMetrics().density;
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        AtomicBoolean canceled = new AtomicBoolean(false);

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackgroundResource(R.drawable.bottom_sheet_background);
        int pad = (int) (20 * density);
        sheet.setPadding(pad, (int) (12 * density), pad, (int) (24 * density));

        View handle = new View(this);
        handle.setBackgroundResource(R.drawable.bottom_sheet_handle);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams((int) (36 * density), (int) (4 * density));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = (int) (14 * density);
        sheet.addView(handle, hLp);

        TextView heading = new TextView(this);
        heading.setText("Roblox Quick Sign-In");
        heading.setTextColor(getColor(R.color.ocean_ink));
        heading.setTextSize(18f);
        heading.setTypeface(null, Typeface.BOLD);
        sheet.addView(heading);

        TextView sub = new TextView(this);
        sub.setText("Rustudio flow: confirms on roblox.com/crossdevicelogin/ConfirmCode and trades the code for a dedicated Keystore-encrypted session. Your browser cookies are never read.");
        sub.setTextColor(getColor(R.color.ocean_muted));
        sub.setTextSize(12f);
        sub.setPadding(0, (int) (4 * density), 0, (int) (14 * density));
        sheet.addView(sub);

        TextView codeView = new TextView(this);
        codeView.setText("…");
        codeView.setTextSize(30f);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setLetterSpacing(0.18f);
        codeView.setTextColor(getColor(R.color.ocean_ink));
        codeView.setGravity(Gravity.CENTER);
        codeView.setBackgroundResource(R.drawable.auth_field_background);
        codeView.setPadding(pad, (int) (14 * density), pad, (int) (14 * density));
        sheet.addView(codeView);

        TextView statusView = new TextView(this);
        statusView.setText("Requesting sign-in code from Roblox…");
        statusView.setTextColor(getColor(R.color.ocean_muted));
        statusView.setTextSize(12f);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, (int) (10 * density), 0, (int) (10 * density));
        sheet.addView(statusView);

        CheckBox mirrorCb = new CheckBox(this);
        mirrorCb.setText("Also mirror encrypted v2_gcm envelope to ~/auth.json (0600)");
        mirrorCb.setChecked(OceanAuthJsonStore.isCookieMirrorEnabled(this));
        mirrorCb.setTextColor(getColor(R.color.ocean_muted));
        mirrorCb.setTextSize(11f);
        sheet.addView(mirrorCb);

        final String[] activeCode = {""};
        Button copyBtn = createSecondaryButton("Copy Code", density);
        copyBtn.setEnabled(false);
        copyBtn.setOnClickListener(v -> {
            if (activeCode[0].isEmpty()) return;
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Roblox Quick Login Code", activeCode[0]));
            Toast.makeText(this, "Code copied: " + activeCode[0], Toast.LENGTH_SHORT).show();
        });
        sheet.addView(copyBtn);

        Button openConfirmBtn = createPrimaryButton("Open Confirm Page (Built-In Browser)", density);
        openConfirmBtn.setEnabled(false);
        openConfirmBtn.setOnClickListener(v -> {
            Intent b = new Intent(this, studio.ocean.app.browser.BrowserActivity.class);
            b.putExtra(studio.ocean.app.browser.BrowserActivity.EXTRA_INITIAL_URL,
                    studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.CONFIRM_URL);
            startActivity(b);
        });
        sheet.addView(openConfirmBtn);

        Button cancelBtn = createSecondaryButton("Cancel", density);
        cancelBtn.setOnClickListener(v -> {
            canceled.set(true);
            studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.clearPending(this);
            dialog.dismiss();
        });
        sheet.addView(cancelBtn);

        dialog.setOnDismissListener(d -> canceled.set(true));
        dialog.setContentView(sheet);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();

        new Thread(() -> {
            try {
                studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.PendingSession session =
                        studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.loadPending(this);
                if (session == null) {
                    session = studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.start();
                    studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.savePending(this, session);
                }
                final String code = session.code;
                activeCode[0] = code;
                runOnUiThread(() -> {
                    codeView.setText(code);
                    copyBtn.setEnabled(true);
                    openConfirmBtn.setEnabled(true);
                    statusView.setText("Enter " + code + " on roblox.com/crossdevicelogin/ConfirmCode and approve.");
                });

                int transientErrors = 0;
                while (!canceled.get()) {
                    try {
                        studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.StatusResult st = session.pollStatus();
                        transientErrors = 0;
                        if (st.kind == studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.StatusKind.USER_LINKED) {
                            final String who = st.accountName != null ? " as @" + st.accountName : "";
                            runOnUiThread(() -> statusView.setText("Code entered" + who + " — tap Confirm in Roblox…"));
                        } else if (st.kind == studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.StatusKind.VALIDATED) {
                            runOnUiThread(() -> statusView.setText("Confirmed! Exchanging for encrypted session…"));
                            String cookie = session.exchangeForCookie();
                            studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.clearPending(this);
                            SessionCookieFallback.VerifyResult vr = SessionCookieFallback.verifyLive(
                                    studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.AUTHENTICATED_URL,
                                    cookie,
                                    ProviderTemplateRegistry.VERIFY_COOKIE_SESSION,
                                    "id",
                                    "");
                            if (!vr.ok) {
                                runOnUiThread(() -> statusView.setText("✗ Verification failed: " + vr.message));
                                return;
                            }
                            boolean mirror = mirrorCb.isChecked();
                            SessionCookieFallback.saveEncryptedConnection(
                                    this,
                                    ProviderRegistry.ID_ROBLOX,
                                    "Roblox",
                                    "https://users.roblox.com",
                                    studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.AUTHENTICATED_URL,
                                    cookie,
                                    ProviderTemplateRegistry.VERIFY_COOKIE_SESSION,
                                    mirror);
                            runOnUiThread(() -> {
                                Toast.makeText(this, "Roblox connected (Keystore encrypted)", Toast.LENGTH_SHORT).show();
                                renderProviders();
                                OceanMcpHostService.notifyToolsChanged();
                                dialog.dismiss();
                            });
                            return;
                        } else if (st.kind == studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.StatusKind.CANCELLED) {
                            studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.clearPending(this);
                            runOnUiThread(() -> statusView.setText("Sign-in cancelled in Roblox browser."));
                            return;
                        } else if (st.kind == studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.StatusKind.EXPIRED) {
                            studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.clearPending(this);
                            runOnUiThread(() -> statusView.setText("Code expired. Close and tap Quick Sign-In to try again."));
                            return;
                        }
                    } catch (Exception pollErr) {
                        transientErrors++;
                        if (transientErrors >= 6 || String.valueOf(pollErr.getMessage()).contains("extra verification")) {
                            studio.ocean.app.providers.auth.RobloxQuickLoginAdapter.clearPending(this);
                            final String msg = pollErr.getMessage();
                            runOnUiThread(() -> statusView.setText("✗ " + msg));
                            return;
                        }
                    }
                    Thread.sleep(2000L);
                }
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                runOnUiThread(() -> statusView.setText("✗ " + msg));
            }
        }, "ocean-roblox-quick-login").start();
    }

    private View buildConnectionInfoBlock(ProviderDescriptor desc, ProviderConnection conn, float density) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setBackgroundResource(R.drawable.auth_field_background);
        int pad = (int) (12 * density);
        block.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) (12 * density);
        block.setLayoutParams(lp);

        block.addView(createMetaRow("Account / Session", conn.displayAccount, density));
        block.addView(createMetaRow("Auth Strategy", conn.strategy.displayName, density));
        block.addView(createMetaRow("Active Model", conn.selectedModel, density));
        if (conn.strategy == AuthStrategy.OFFICIAL_CLI) {
            OfficialCliAdapter adapter = resolveCliAdapter(desc.id);
            if (adapter != null) {
                block.addView(createMetaRow("CLI Executable", desc.officialCliName, density));
                block.addView(createMetaRow("CLI Version", adapter.getVersion(), density));
            }
        }
        if (conn.baseUrl != null && !conn.baseUrl.isEmpty()) {
            block.addView(createMetaRow("Endpoint URL", conn.baseUrl, density));
        }
        String lastVerified = conn.lastValidatedAtEpochMs > 0
                ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date(conn.lastValidatedAtEpochMs))
                : "Not yet verified";
        block.addView(createMetaRow("Last Verified", lastVerified, density));
        return block;
    }

    private View buildQuotaBlock(ProviderConnection conn, float density) {
        QuotaSnapshot qs = conn.quota != null ? conn.quota : quotaService.inspect(conn);

        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setBackgroundResource(R.drawable.auth_field_background);
        int pad = (int) (12 * density);
        block.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) (12 * density);
        block.setLayoutParams(lp);

        TextView label = new TextView(this);
        label.setText("QUOTA & ENTITLEMENT");
        label.setTextColor(getColor(R.color.ocean_muted));
        label.setTextSize(11f);
        label.setTypeface(null, Typeface.BOLD);
        label.setPadding(0, 0, 0, (int) (4 * density));
        block.addView(label);

        block.addView(createMetaRow("Plan Tier", qs.planTier, density));
        block.addView(createMetaRow("Confidence Level", qs.confidence.name(), density));
        block.addView(createMetaRow("Usage Details", qs.formatSummary(), density));
        block.addView(createMetaRow("Source", qs.source, density));
        return block;
    }

    private static boolean tmplIsCustomWebViewOnly(ProviderTemplateRegistry.Template tmpl) {
        return tmpl != null && tmpl.isCustom && ProviderTemplateRegistry.AUTH_WEBVIEW_COOKIE.equals(tmpl.authMode);
    }

    private View buildToolsBlock(ProviderTemplateRegistry.Template tmpl, ProviderConnection conn, float density) {
        boolean isCookie = conn != null && conn.scopes != null && conn.scopes.contains("session:cookie");
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setBackgroundResource(R.drawable.auth_field_background);
        int pad = (int) (12 * density);
        block.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) (12 * density);
        block.setLayoutParams(lp);

        int activeCount = 0;
        for (ProviderTemplateRegistry.ToolSpec spec : tmpl.toolsManifest) {
            if (spec.allows(isCookie)) activeCount++;
        }

        TextView label = new TextView(this);
        label.setText("EXPOSED TOOLS / MCP (" + activeCount + " active / " + tmpl.toolsManifest.size() + " total)");
        label.setTextColor(getColor(R.color.ocean_muted));
        label.setTextSize(11f);
        label.setTypeface(null, Typeface.BOLD);
        label.setPadding(0, 0, 0, (int) (6 * density));
        block.addView(label);

        for (ProviderTemplateRegistry.ToolSpec spec : tmpl.toolsManifest) {
            boolean enabled = spec.allows(isCookie);
            TextView line = new TextView(this);
            String badge = enabled ? "[ACTIVE]" : (isCookie ? "[NEEDS API/OAUTH]" : "[COOKIE ONLY]");
            line.setText((enabled ? "✓ " : "○ ") + spec.name + "  " + badge);
            line.setTextColor(getColor(enabled ? R.color.ocean_ink : R.color.ocean_muted));
            line.setTextSize(11f);
            line.setTypeface(Typeface.MONOSPACE);
            line.setPadding(0, (int) (2 * density), 0, (int) (2 * density));
            block.addView(line);
        }
        return block;
    }

    private void launchBuiltInWebViewAuth(ProviderTemplateRegistry.Template tmpl) {
        if (tmpl == null || tmpl.loginUrl.isEmpty()) {
            Toast.makeText(this, "No login URL configured for this template.", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean optInMirror = OceanAuthJsonStore.isCookieMirrorEnabled(this);
        Intent intent = SessionCookieFallback.createBrowserAuthIntent(
                this,
                tmpl.id,
                tmpl.name,
                tmpl.loginUrl,
                tmpl.successUrlPattern,
                tmpl.preferredVerifyUrl(ProviderTemplateRegistry.VERIFY_COOKIE_SESSION),
                tmpl.apiBaseUrl,
                optInMirror
        );
        authBrowserLauncher.launch(intent);
    }

    private void showAddCustomConnectionDialog() {
        showAddCustomConnectionDialog(null);
    }

    private void showAddCustomConnectionDialog(@Nullable BrowserCookieVaultStore.SavedEntry prefill) {
        float density = getResources().getDisplayMetrics().density;
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        ScrollView scroll = new ScrollView(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackgroundResource(R.drawable.bottom_sheet_background);
        int pad = (int) (20 * density);
        sheet.setPadding(pad, (int) (12 * density), pad, (int) (24 * density));

        View handle = new View(this);
        handle.setBackgroundResource(R.drawable.bottom_sheet_handle);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams((int) (36 * density), (int) (4 * density));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = (int) (14 * density);
        sheet.addView(handle, hLp);

        TextView heading = new TextView(this);
        heading.setText("Add Custom Connection");
        heading.setTextColor(getColor(R.color.ocean_ink));
        heading.setTextSize(18f);
        heading.setTypeface(null, Typeface.BOLD);
        sheet.addView(heading);

        TextView sub = new TextView(this);
        sub.setText("Fields adapt to your chosen Auth Mode. Secrets are sealed strictly in Android Keystore (AES-256-GCM).");
        sub.setTextColor(getColor(R.color.ocean_muted));
        sub.setTextSize(12f);
        sub.setPadding(0, (int) (4 * density), 0, (int) (10 * density));
        sheet.addView(sub);

        final String[] linkedSavedSessionId = {prefill != null ? prefill.id : null};
        final String[] selectedMode = {ProviderTemplateRegistry.AUTH_WEBVIEW_COOKIE};
        final boolean[] verifyEditedManually = {prefill != null && !prefill.currentUrl.isEmpty()};

        // Auth Mode selector placed up front so dynamic fields immediately respond.
        TextView modeLbl = new TextView(this);
        modeLbl.setText("Auth Mode");
        modeLbl.setTextColor(getColor(R.color.ocean_ink));
        modeLbl.setTypeface(null, Typeface.BOLD);
        modeLbl.setTextSize(12f);
        modeLbl.setPadding(0, (int) (4 * density), 0, (int) (6 * density));
        sheet.addView(modeLbl);

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        Button mCookie = createSecondaryButton("WebView Cookie", density);
        Button mApi = createSecondaryButton("Bearer / Key", density);
        Button mPkce = createSecondaryButton("OAuth PKCE", density);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(0, (int) (40 * density), 1f);
        mp.setMarginEnd((int) (6 * density));
        LinearLayout.LayoutParams mpLast = new LinearLayout.LayoutParams(0, (int) (40 * density), 1f);
        modeRow.addView(mCookie, mp);
        modeRow.addView(mApi, mp);
        modeRow.addView(mPkce, mpLast);
        sheet.addView(modeRow);

        Field nameField = field("Service Name", prefill != null ? prefill.displayServiceName() : "");
        nameField.input.setHint("e.g. My Gateway / Vercel / HF");

        Field loginField = field("Login URL (Built-In WebView)", prefill != null
                ? (prefill.loginUrl.isEmpty() ? prefill.origin : prefill.loginUrl) : "");
        loginField.input.setHint("https://service.example.com/login");

        Field apiField = field("Base API / /v1 Endpoint URL", prefill != null ? prefill.origin : "");
        apiField.input.setHint("https://api.example.com/v1");

        Field bearerKeyField = field("API Key / Bearer Token", "");
        bearerKeyField.input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        bearerKeyField.input.setHint("sk-... / gsk_... / Bearer token");

        Field verifyField = field("Verify URL (auto-defaults if blank)", prefill != null
                ? (prefill.currentUrl.isEmpty() ? prefill.origin : prefill.currentUrl) : "");
        verifyField.input.setHint("https://service.example.com/ or /v1/models");

        // Live auto-default Verify URL -> <base>/v1/models in Bearer / Key mode unless manually edited.
        final boolean[] updatingVerifyAuto = {false};
        verifyField.input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!updatingVerifyAuto[0]) verifyEditedManually[0] = (s != null && s.length() > 0);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        apiField.input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (ProviderTemplateRegistry.AUTH_API_KEY.equals(selectedMode[0]) && !verifyEditedManually[0]) {
                    String auto = studio.ocean.app.providers.auth.CustomOAuthPkceClient.defaultBearerVerifyUrl(
                            s == null ? "" : s.toString());
                    updatingVerifyAuto[0] = true;
                    verifyField.input.setText(auto);
                    updatingVerifyAuto[0] = false;
                }
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        // OAuth PKCE container: copyable redirect URIs, Client ID, optional Client Secret, Authorize URL, Token URL, Scopes
        LinearLayout pkceBox = new LinearLayout(this);
        pkceBox.setOrientation(LinearLayout.VERTICAL);

        TextView redirHdr = new TextView(this);
        redirHdr.setText("Redirect URIs (tap to copy)");
        redirHdr.setTextColor(getColor(R.color.ocean_ink));
        redirHdr.setTypeface(null, Typeface.BOLD);
        redirHdr.setTextSize(12f);
        redirHdr.setPadding(0, (int) (10 * density), 0, (int) (4 * density));
        pkceBox.addView(redirHdr);

        String schemeRedir = "ocean://auth/callback";
        String loopbackRedir = "http://127.0.0.1:<port>/callback";
        Button chipScheme = createSecondaryButton("Copy: " + schemeRedir, density);
        chipScheme.setTextSize(11f);
        chipScheme.setOnClickListener(v -> copyToClipboard("OAuth Redirect URI", schemeRedir));
        pkceBox.addView(chipScheme);
        Button chipLoop = createSecondaryButton("Copy: " + loopbackRedir, density);
        chipLoop.setTextSize(11f);
        chipLoop.setOnClickListener(v -> copyToClipboard("Loopback Redirect Pattern", "http://127.0.0.1:8787/callback"));
        pkceBox.addView(chipLoop);

        Field oauthClientIdField = field("Client ID", "");
        oauthClientIdField.input.setHint("Public or desktop app client_id");
        pkceBox.addView(oauthClientIdField.container);

        Field oauthClientSecretField = field("Client Secret (optional — sealed in Keystore)", "");
        oauthClientSecretField.input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        oauthClientSecretField.input.setHint("Required only for confidential/desktop apps");
        pkceBox.addView(oauthClientSecretField.container);

        Field oauthAuthUrlField = field("Authorize URL", "");
        oauthAuthUrlField.input.setHint("https://provider.example.com/oauth/authorize");
        pkceBox.addView(oauthAuthUrlField.container);

        Field oauthTokenUrlField = field("Token URL", "");
        oauthTokenUrlField.input.setHint("https://provider.example.com/oauth/token");
        pkceBox.addView(oauthTokenUrlField.container);

        Field oauthScopesField = field("Scopes (optional)", "");
        oauthScopesField.input.setHint("e.g. openid profile email offline_access");
        pkceBox.addView(oauthScopesField.container);

        // Saved Browser Sessions picker (shown ONLY in WebView Cookie mode)
        LinearLayout savedPickerBox = new LinearLayout(this);
        savedPickerBox.setOrientation(LinearLayout.VERTICAL);

        TextView linkedHint = new TextView(this);
        linkedHint.setTextColor(0xFF0F766E);
        linkedHint.setTextSize(11f);
        linkedHint.setPadding(0, (int) (4 * density), 0, (int) (6 * density));
        Runnable applyPrefillOAuthMeta = () -> {
            String sid = linkedSavedSessionId[0];
            if (sid == null || sid.isEmpty()) return;
            String rawMeta = BrowserCookieVaultStore.getDecryptedOAuthMeta(this, sid);
            if (rawMeta == null || rawMeta.trim().isEmpty()) return;
            try {
                org.json.JSONObject mo = new org.json.JSONObject(rawMeta);
                if (!mo.optString("client_id", "").isEmpty()) oauthClientIdField.input.setText(mo.optString("client_id"));
                if (!mo.optString("client_secret", "").isEmpty()) oauthClientSecretField.input.setText(mo.optString("client_secret"));
                if (!mo.optString("authorize_url", "").isEmpty()) oauthAuthUrlField.input.setText(mo.optString("authorize_url"));
                if (!mo.optString("token_url", "").isEmpty()) oauthTokenUrlField.input.setText(mo.optString("token_url"));
                if (!mo.optString("scope", "").isEmpty()) oauthScopesField.input.setText(mo.optString("scope"));
            } catch (Throwable ignored) {}
        };
        if (prefill != null) {
            linkedHint.setText("✓ Linked encrypted browser session: " + prefill.domain + " · " + prefill.sealedFieldsSummary());
            linkedHint.setVisibility(View.VISIBLE);
            applyPrefillOAuthMeta.run();
        } else {
            linkedHint.setVisibility(View.GONE);
        }

        List<BrowserCookieVaultStore.SavedEntry> savedSessions = BrowserCookieVaultStore.listAll(this);
        if (!savedSessions.isEmpty()) {
            TextView pickerLbl = new TextView(this);
            pickerLbl.setText("SAVED BROWSER SESSIONS (TAP TO AUTO-FILL)");
            pickerLbl.setTextColor(getColor(R.color.ocean_muted));
            pickerLbl.setTextSize(10.5f);
            pickerLbl.setTypeface(null, Typeface.BOLD);
            pickerLbl.setPadding(0, (int) (10 * density), 0, (int) (6 * density));
            savedPickerBox.addView(pickerLbl);

            for (BrowserCookieVaultStore.SavedEntry entry : savedSessions) {
                Button chip = createSecondaryButton(
                        "● " + entry.domain + "  (" + entry.sealedFieldsSummary() + ")", density);
                chip.setTextSize(11f);
                chip.setOnClickListener(v -> {
                    nameField.input.setText(entry.displayServiceName());
                    loginField.input.setText(entry.loginUrl.isEmpty() ? entry.origin : entry.loginUrl);
                    apiField.input.setText(entry.origin);
                    verifyEditedManually[0] = true;
                    verifyField.input.setText(entry.currentUrl.isEmpty() ? entry.origin : entry.currentUrl);
                    linkedSavedSessionId[0] = entry.id;
                    applyPrefillOAuthMeta.run();
                    linkedHint.setText("✓ Linked encrypted browser session: " + entry.domain + " · " + entry.sealedFieldsSummary());
                    linkedHint.setVisibility(View.VISIBLE);
                });
                savedPickerBox.addView(chip);
            }
        }
        savedPickerBox.addView(linkedHint);

        sheet.addView(savedPickerBox);
        sheet.addView(nameField.container);
        sheet.addView(loginField.container);
        sheet.addView(apiField.container);
        sheet.addView(bearerKeyField.container);
        sheet.addView(pkceBox);
        sheet.addView(verifyField.container);

        Button saveBtn = createPrimaryButton("Save & Connect", density);
        Runnable paintModes = () -> {
            String mode = selectedMode[0];
            boolean isCookie = ProviderTemplateRegistry.AUTH_WEBVIEW_COOKIE.equals(mode);
            boolean isBearer = ProviderTemplateRegistry.AUTH_API_KEY.equals(mode);
            boolean isPkce = ProviderTemplateRegistry.AUTH_OAUTH_PKCE.equals(mode);
            styleModeButton(mCookie, isCookie);
            styleModeButton(mApi, isBearer);
            styleModeButton(mPkce, isPkce);
            savedPickerBox.setVisibility(isCookie ? View.VISIBLE : View.GONE);
            loginField.container.setVisibility(isCookie ? View.VISIBLE : View.GONE);
            bearerKeyField.container.setVisibility(isBearer ? View.VISIBLE : View.GONE);
            pkceBox.setVisibility(isPkce ? View.VISIBLE : View.GONE);
            TextView apiLabel = (TextView) apiField.container.getChildAt(0);
            apiLabel.setText(isBearer ? "Base API / /v1 Endpoint URL" : "Base API / /v1 Endpoint URL (optional)");
            if (isBearer && !verifyEditedManually[0]) {
                updatingVerifyAuto[0] = true;
                verifyField.input.setText(studio.ocean.app.providers.auth.CustomOAuthPkceClient.defaultBearerVerifyUrl(
                        apiField.input.getText().toString()));
                updatingVerifyAuto[0] = false;
            }
            saveBtn.setText(isPkce ? "Save & Launch OAuth PKCE" : (isBearer ? "Verify Key & Connect" : "Save & Connect"));
        };
        paintModes.run();
        mCookie.setOnClickListener(v -> { selectedMode[0] = ProviderTemplateRegistry.AUTH_WEBVIEW_COOKIE; paintModes.run(); });
        mApi.setOnClickListener(v -> {
            selectedMode[0] = ProviderTemplateRegistry.AUTH_API_KEY;
            linkedSavedSessionId[0] = null;
            linkedHint.setVisibility(View.GONE);
            paintModes.run();
        });
        mPkce.setOnClickListener(v -> {
            selectedMode[0] = ProviderTemplateRegistry.AUTH_OAUTH_PKCE;
            linkedSavedSessionId[0] = null;
            linkedHint.setVisibility(View.GONE);
            paintModes.run();
        });

        CheckBox mirrorCb = new CheckBox(this);
        mirrorCb.setText("Mirror encrypted v2_gcm envelope to ~/auth.json (0600)");
        mirrorCb.setChecked(OceanAuthJsonStore.isCookieMirrorEnabled(this));
        mirrorCb.setTextColor(getColor(R.color.ocean_muted));
        mirrorCb.setTextSize(11.5f);
        mirrorCb.setPadding(0, (int) (10 * density), 0, (int) (6 * density));
        sheet.addView(mirrorCb);

        TextView errText = new TextView(this);
        errText.setTextColor(0xFFDC2626);
        errText.setTextSize(12f);
        errText.setVisibility(View.GONE);
        errText.setPadding(0, (int) (4 * density), 0, (int) (8 * density));
        sheet.addView(errText);

        saveBtn.setOnClickListener(v -> {
            String name = nameField.input.getText().toString().trim();
            String loginUrl = loginField.input.getText().toString().trim();
            String apiUrl = apiField.input.getText().toString().trim();
            String verifyUrl = verifyField.input.getText().toString().trim();
            String mode = selectedMode[0];
            boolean mirrorOptIn = mirrorCb.isChecked();

            if (name.isEmpty()) {
                errText.setText("Service Name is required.");
                errText.setVisibility(View.VISIBLE);
                return;
            }

            // Branch 1: OAuth PKCE
            if (ProviderTemplateRegistry.AUTH_OAUTH_PKCE.equals(mode)) {
                String clientId = oauthClientIdField.input.getText().toString().trim();
                String clientSecret = oauthClientSecretField.input.getText().toString().trim();
                String authUrl = oauthAuthUrlField.input.getText().toString().trim();
                String tokenUrl = oauthTokenUrlField.input.getText().toString().trim();
                String scopes = oauthScopesField.input.getText().toString().trim();
                if (clientId.isEmpty() || authUrl.isEmpty() || tokenUrl.isEmpty()) {
                    errText.setText("Client ID, Authorize URL, and Token URL are required for OAuth PKCE.");
                    errText.setVisibility(View.VISIBLE);
                    return;
                }
                if (!authUrl.toLowerCase(java.util.Locale.ROOT).startsWith("https://")
                        || !tokenUrl.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                    errText.setText("Authorize URL and Token URL must use HTTPS.");
                    errText.setVisibility(View.VISIBLE);
                    return;
                }
                OceanAuthJsonStore.setCookieMirrorEnabled(this, mirrorOptIn);
                ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.createCustom(
                        name, authUrl, apiUrl, verifyUrl, mode);
                ProviderTemplateRegistry.saveCustom(this, tmpl);
                studio.ocean.app.providers.auth.CustomOAuthPkceClient.Config cfg =
                        new studio.ocean.app.providers.auth.CustomOAuthPkceClient.Config(
                                tmpl.id, tmpl.name, clientId, authUrl, tokenUrl, scopes, apiUrl, verifyUrl);
                try {
                    studio.ocean.app.providers.auth.CustomOAuthPkceClient.saveConfig(this, cfg, clientSecret);
                } catch (SecurityException se) {
                    errText.setText("✗ Keystore unavailable (fail-closed): " + se.getMessage());
                    errText.setVisibility(View.VISIBLE);
                    return;
                }
                dialog.dismiss();
                renderProviders();
                showCustomOAuthPkceSheet(cfg, mirrorOptIn);
                return;
            }

            // Branch 2: Bearer / API Key
            if (ProviderTemplateRegistry.AUTH_API_KEY.equals(mode)) {
                String token = SessionCookieFallback.sanitizeCredential(bearerKeyField.input.getText().toString());
                if (apiUrl.isEmpty() && verifyUrl.isEmpty()) {
                    errText.setText("Provide a Base API / /v1 URL or Verify URL.");
                    errText.setVisibility(View.VISIBLE);
                    return;
                }
                if (token == null) {
                    errText.setText("Enter a valid API Key / Bearer Token (at least 8 characters).");
                    errText.setVisibility(View.VISIBLE);
                    return;
                }
                String finalVerify = verifyUrl.isEmpty()
                        ? studio.ocean.app.providers.auth.CustomOAuthPkceClient.defaultBearerVerifyUrl(apiUrl)
                        : verifyUrl;
                OceanAuthJsonStore.setCookieMirrorEnabled(this, mirrorOptIn);
                ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.createCustom(
                        name, "", apiUrl, finalVerify, mode);
                ProviderTemplateRegistry.saveCustom(this, tmpl);
                saveBtn.setEnabled(false);
                saveBtn.setText("Verifying key…");
                errText.setVisibility(View.GONE);
                new Thread(() -> {
                    SessionCookieFallback.VerifyResult vr = SessionCookieFallback.verifyLive(
                            finalVerify, token, ProviderTemplateRegistry.VERIFY_BEARER_API, "", "");
                    runOnUiThread(() -> {
                        if (!vr.ok) {
                            saveBtn.setEnabled(true);
                            saveBtn.setText("Verify Key & Connect");
                            errText.setText("✗ " + vr.message);
                            errText.setVisibility(View.VISIBLE);
                            return;
                        }
                        try {
                            SessionCookieFallback.saveEncryptedConnection(
                                    this, tmpl.id, tmpl.name, apiUrl, finalVerify, token,
                                    ProviderTemplateRegistry.VERIFY_BEARER_API, mirrorOptIn);
                            dialog.dismiss();
                            renderProviders();
                            OceanMcpHostService.notifyToolsChanged();
                            Toast.makeText(this, tmpl.name + " verified & connected", Toast.LENGTH_SHORT).show();
                        } catch (SecurityException se) {
                            saveBtn.setEnabled(true);
                            saveBtn.setText("Verify Key & Connect");
                            errText.setText("✗ Keystore unavailable (fail-closed): " + se.getMessage());
                            errText.setVisibility(View.VISIBLE);
                        }
                    });
                }, "ocean-custom-bearer-verify").start();
                return;
            }

            // Branch 3: WebView Session Cookie
            if (loginUrl.isEmpty()) {
                errText.setText("WebView Session Cookie mode requires a Login URL.");
                errText.setVisibility(View.VISIBLE);
                return;
            }
            OceanAuthJsonStore.setCookieMirrorEnabled(this, mirrorOptIn);
            ProviderTemplateRegistry.Template tmpl = ProviderTemplateRegistry.createCustom(
                    name, loginUrl, apiUrl, verifyUrl, mode);
            ProviderTemplateRegistry.saveCustom(this, tmpl);

            if (linkedSavedSessionId[0] != null) {
                String savedId = linkedSavedSessionId[0];
                String decryptedCookie = BrowserCookieVaultStore.getDecryptedCookie(this, savedId);
                if (decryptedCookie == null || decryptedCookie.trim().isEmpty()) {
                    errText.setText("Saved browser session is missing or Keystore unavailable. Re-open in Built-In WebView.");
                    errText.setVisibility(View.VISIBLE);
                    return;
                }
                String vTarget = tmpl.preferredVerifyUrl(ProviderTemplateRegistry.VERIFY_COOKIE_SESSION);
                if (vTarget.isEmpty()) vTarget = verifyUrl.isEmpty() ? apiUrl : verifyUrl;
                final String finalVerify = vTarget;
                saveBtn.setEnabled(false);
                saveBtn.setText("Verifying saved session…");
                errText.setVisibility(View.GONE);
                new Thread(() -> {
                    SessionCookieFallback.VerifyResult vr = SessionCookieFallback.verifyLive(
                            finalVerify, decryptedCookie,
                            ProviderTemplateRegistry.VERIFY_COOKIE_SESSION, "", "");
                    runOnUiThread(() -> {
                        if (!vr.ok) {
                            saveBtn.setEnabled(true);
                            saveBtn.setText("Save & Connect");
                            errText.setText("✗ " + vr.message);
                            errText.setVisibility(View.VISIBLE);
                            return;
                        }
                        try {
                            SessionCookieFallback.saveEncryptedConnection(
                                    this, tmpl.id, tmpl.name, tmpl.apiBaseUrl,
                                    finalVerify, decryptedCookie,
                                    ProviderTemplateRegistry.VERIFY_COOKIE_SESSION,
                                    mirrorOptIn);
                            dialog.dismiss();
                            renderProviders();
                            OceanMcpHostService.notifyToolsChanged();
                            Toast.makeText(this, tmpl.name + " connected using saved encrypted session", Toast.LENGTH_SHORT).show();
                        } catch (SecurityException se) {
                            saveBtn.setEnabled(true);
                            saveBtn.setText("Save & Connect");
                            errText.setText("✗ Keystore unavailable (fail-closed): " + se.getMessage());
                            errText.setVisibility(View.VISIBLE);
                        }
                    });
                }, "ocean-saved-session-custom-verify").start();
                return;
            }

            dialog.dismiss();
            renderProviders();
            launchBuiltInWebViewAuth(tmpl);
        });
        sheet.addView(saveBtn);

        Button cancelBtn = createSecondaryButton("Cancel", density);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        sheet.addView(cancelBtn);

        scroll.addView(sheet);
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void copyToClipboard(String label, String text) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
            Toast.makeText(this, "Copied: " + text, Toast.LENGTH_SHORT).show();
        }
    }

    private void showCustomOAuthPkceSheet(studio.ocean.app.providers.auth.CustomOAuthPkceClient.Config cfg,
                                          boolean mirrorAuthJson) {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackgroundResource(R.drawable.bottom_sheet_background);
        int pad = (int) (20 * density);
        sheet.setPadding(pad, (int) (12 * density), pad, (int) (24 * density));

        View handle = new View(this);
        handle.setBackgroundResource(R.drawable.bottom_sheet_handle);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams((int) (36 * density), (int) (4 * density));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = (int) (14 * density);
        sheet.addView(handle, hLp);

        TextView title = new TextView(this);
        title.setText(cfg.name + " · OAuth PKCE");
        title.setTextColor(getColor(R.color.ocean_ink));
        title.setTextSize(18f);
        title.setTypeface(null, Typeface.BOLD);
        sheet.addView(title);

        TextView status = new TextView(this);
        status.setText("Starting loopback callback listener…");
        status.setTextColor(getColor(R.color.ocean_muted));
        status.setTextSize(12f);
        status.setPadding(0, (int) (6 * density), 0, (int) (10 * density));
        sheet.addView(status);

        Button copyRedirectBtn = createSecondaryButton("Copy Redirect URI", density);
        copyRedirectBtn.setEnabled(false);
        sheet.addView(copyRedirectBtn);

        Button reopenBrowserBtn = createSecondaryButton("Open Login in Browser", density);
        reopenBrowserBtn.setEnabled(false);
        sheet.addView(reopenBrowserBtn);

        Field pasteRedirectField = field("Paste Redirect URL (Recovery)", "");
        pasteRedirectField.input.setHint("http://127.0.0.1:<port>/callback?code=...&state=...");
        sheet.addView(pasteRedirectField.container);

        Button exchangeBtn = createPrimaryButton("Exchange Code & Connect", density);
        sheet.addView(exchangeBtn);

        Button closeBtn = createSecondaryButton("Cancel", density);
        sheet.addView(closeBtn);

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(sheet);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();

        final studio.ocean.app.mcp.OAuthLoopbackReceiver[] receiverHolder = {null};
        final studio.ocean.app.providers.auth.CustomOAuthPkceClient.PendingTx[] txHolder = {null};

        Runnable cleanup = () -> {
            if (receiverHolder[0] != null) {
                receiverHolder[0].close();
                receiverHolder[0] = null;
            }
        };
        dialog.setOnDismissListener(d -> cleanup.run());
        closeBtn.setOnClickListener(v -> { cleanup.run(); dialog.dismiss(); });

        final java.util.function.Consumer<String> doExchange = callbackUrl -> {
            runOnUiThread(() -> {
                exchangeBtn.setEnabled(false);
                status.setText("Exchanging authorization code & verifying live…");
            });
            new Thread(() -> {
                studio.ocean.app.providers.auth.CustomOAuthPkceClient.ExchangeResult res =
                        studio.ocean.app.providers.auth.CustomOAuthPkceClient.exchangeFromCallbackUrl(
                                this, txHolder[0], callbackUrl, mirrorAuthJson);
                runOnUiThread(() -> {
                    exchangeBtn.setEnabled(true);
                    if (res.ok) {
                        cleanup.run();
                        dialog.dismiss();
                        renderProviders();
                        Toast.makeText(this, res.message, Toast.LENGTH_LONG).show();
                    } else {
                        status.setTextColor(0xFFDC2626);
                        status.setText("✗ " + res.message);
                    }
                });
            }, "ocean-custom-pkce-exchange").start();
        };

        exchangeBtn.setOnClickListener(v -> doExchange.accept(pasteRedirectField.input.getText().toString()));

        new Thread(() -> {
            try {
                studio.ocean.app.mcp.OAuthLoopbackReceiver rec =
                        new studio.ocean.app.mcp.OAuthLoopbackReceiver(0, "/callback", null, "127.0.0.1");
                receiverHolder[0] = rec;
                studio.ocean.app.providers.auth.CustomOAuthPkceClient.PendingTx tx =
                        studio.ocean.app.providers.auth.CustomOAuthPkceClient.begin(this, cfg, rec.redirectUri());
                txHolder[0] = tx;
                rec.listen(tx.state, new studio.ocean.app.mcp.OAuthLoopbackReceiver.Listener() {
                    @Override public void received(String callback) { doExchange.accept(callback); }
                    @Override public void failed(String message) {
                        runOnUiThread(() -> {
                            status.setTextColor(getColor(R.color.ocean_muted));
                            status.setText(message + "\nIf your browser showed a localhost redirect URL, paste it above and tap Exchange Code & Connect.");
                        });
                    }
                });
                runOnUiThread(() -> {
                    copyRedirectBtn.setEnabled(true);
                    copyRedirectBtn.setText("Copy: " + tx.redirectUri);
                    copyRedirectBtn.setOnClickListener(v -> copyToClipboard("OAuth Redirect URI", tx.redirectUri));
                    reopenBrowserBtn.setEnabled(true);
                    reopenBrowserBtn.setText("Open Login in Ocean Browser");
                    reopenBrowserBtn.setOnClickListener(v -> launchInOceanOAuthBrowser(tx.authUrl, cfg.name, doExchange));
                    status.setText("Listening on " + tx.redirectUri + "\nComplete login inside Ocean Browser — the redirect is captured automatically (or paste it below).");
                    reopenBrowserBtn.performClick();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    status.setTextColor(0xFFDC2626);
                    status.setText("✗ " + e.getMessage());
                });
            }
        }, "ocean-custom-pkce-start").start();
    }

    private void styleModeButton(Button b, boolean active) {
        b.setAllCaps(false);
        b.setTextSize(11f);
        b.setBackgroundResource(active ? R.drawable.primary_button_background : R.drawable.button_secondary);
        b.setTextColor(getColor(active ? R.color.ocean_background : R.color.ocean_ink));
    }

    private View buildModelsBlock(ProviderDescriptor desc, ProviderConnection conn, float density) {
        List<ModelDescriptor> models = modelCatalogService.discoverModels(conn);
        if (models.isEmpty()) return new View(this);

        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setBackgroundResource(R.drawable.auth_field_background);
        int pad = (int) (12 * density);
        block.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) (16 * density);
        block.setLayoutParams(lp);

        TextView label = new TextView(this);
        label.setText("DISCOVERED MODELS (" + models.size() + ")");
        label.setTextColor(getColor(R.color.ocean_muted));
        label.setTextSize(11f);
        label.setTypeface(null, Typeface.BOLD);
        label.setPadding(0, 0, 0, (int) (6 * density));
        block.addView(label);

        for (ModelDescriptor m : models) {
            LinearLayout mRow = new LinearLayout(this);
            mRow.setOrientation(LinearLayout.HORIZONTAL);
            mRow.setGravity(Gravity.CENTER_VERTICAL);
            mRow.setPadding(0, (int) (4 * density), 0, (int) (4 * density));

            TextView mTitle = new TextView(this);
            mTitle.setText(m.displayName);
            mTitle.setTextColor(getColor(R.color.ocean_ink));
            mTitle.setTextSize(13f);
            mTitle.setTypeface(null, m.modelId.equals(conn.selectedModel) ? Typeface.BOLD : Typeface.NORMAL);
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            mRow.addView(mTitle, tLp);

            if (m.modelId.equals(conn.selectedModel)) {
                TextView activeTag = new TextView(this);
                activeTag.setText("ACTIVE");
                activeTag.setTextColor(getColor(R.color.ocean_ink));
                activeTag.setTextSize(10f);
                activeTag.setTypeface(null, Typeface.BOLD);
                mRow.addView(activeTag);
            }
            block.addView(mRow);
        }
        return block;
    }

    private View createMetaRow(String caption, String value, float density) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, (int) (2 * density), 0, (int) (2 * density));

        TextView cap = new TextView(this);
        cap.setText(caption + ":");
        cap.setTextColor(getColor(R.color.ocean_muted));
        cap.setTextSize(12f);
        cap.setWidth((int) (130 * density));
        row.addView(cap);

        TextView val = new TextView(this);
        val.setText(value != null && !value.isEmpty() ? value : "—");
        val.setTextColor(getColor(R.color.ocean_ink));
        val.setTextSize(12f);
        val.setTypeface(null, Typeface.BOLD);
        row.addView(val);

        return row;
    }

    private Button createPrimaryButton(String text, float density) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(getColor(R.color.ocean_background));
        b.setBackgroundResource(R.drawable.primary_button_background);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (48 * density));
        lp.bottomMargin = (int) (8 * density);
        b.setLayoutParams(lp);
        return b;
    }

    private Button createSecondaryButton(String text, float density) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(getColor(R.color.ocean_ink));
        b.setBackgroundResource(R.drawable.button_secondary);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (48 * density));
        lp.bottomMargin = (int) (8 * density);
        b.setLayoutParams(lp);
        return b;
    }

    // ==========================================
    // Strategy Execution: CLI Bridge
    // ==========================================

    private void connectViaOfficialCli(ProviderDescriptor desc) {
        OfficialCliAdapter adapter = resolveCliAdapter(desc.id);
        if (adapter == null) {
            Toast.makeText(this, "No CLI adapter available for " + desc.title, Toast.LENGTH_SHORT).show();
            return;
        }

        if (!adapter.isInstalled()) {
            String details = "agy".equals(desc.officialCliName)
                    ? "Note: Google's 'agy' CLI binary is not currently bundled in Oceanstudio-packages.\nUse Direct Connect (Full Account OAuth) above — Antigravity's gateway profile was updated to fix the JETBRAINS 400 / project provisioning errors — or enter a Gemini API key below."
                    : "Install via Ocean Packages:\n  ocean-pkg install " + desc.officialCliName;
            OceanModal.create(this)
                    .setTitle("CLI Not Found")
                    .setExplanation("The official CLI ('" + desc.officialCliName + "') was not detected in PATH or the app tools prefix.")
                    .setDetailsText(details)
                    .setPositiveButton("Use API Key", v -> showApiKeyDialog(desc, null))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        boolean authenticated = false;
        if (adapter instanceof AntigravityCliAdapter) authenticated = ((AntigravityCliAdapter) adapter).isSessionAuthenticated();
        else if (adapter instanceof KimiCliAdapter) authenticated = ((KimiCliAdapter) adapter).isSessionAuthenticated();
        else if (adapter instanceof ClaudeCodeCliAdapter) authenticated = ((ClaudeCodeCliAdapter) adapter).isSessionAuthenticated();
        else if (adapter instanceof CodexCliAdapter) authenticated = ((CodexCliAdapter) adapter).isSessionAuthenticated();

        if (!authenticated) {
            String loginCmd = desc.officialCliName + " auth login";
            if (isAntigravityFamily(desc.id) || adapter instanceof AntigravityCliAdapter) {
                loginCmd = ((AntigravityCliAdapter) adapter).loginCommand();
            } else if ("kimi".equals(desc.id)) loginCmd = "kimi login";
            else if ("claude".equals(desc.id)) loginCmd = "claude login";
            else if ("codex".equals(desc.id)) loginCmd = "codex login";

            String usageNote = (adapter instanceof AntigravityCliAdapter)
                    ? "\nCheck quota with: agy usage --json"
                    : "";
            OceanModal.create(this)
                    .setTitle("Authentication Required")
                    .setExplanation("The official '" + desc.officialCliName + "' CLI is installed, but no active account session was detected.")
                    .setDetailsText("Open Ocean Terminal and run:\n  " + loginCmd + usageNote + "\nThen tap Verify once login succeeds.")
                    .setPositiveButton("Verify & Connect", v -> connectViaOfficialCli(desc))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        // Create provisional connection with VERIFYING state (Directive 2 §3.1, §3.2)
        ProviderConnection provisional = new ProviderConnection(
                UUID.randomUUID().toString(),
                desc.id,
                desc.officialCliName + " CLI session",
                AuthStrategy.OFFICIAL_CLI,
                ConnectionStatus.VERIFYING,
                desc.defaultBaseUrl,
                desc.defaultModel,
                null,
                desc.officialCliName + "_active",
                null,
                null,
                null,
                null,
                System.currentTimeMillis()
        );
        QuotaSnapshot qs = quotaService.inspect(provisional);
        if (adapter instanceof AntigravityCliAdapter) {
            String usageRaw = ((AntigravityCliAdapter) adapter).fetchUsageJson();
            if (usageRaw != null && !usageRaw.isEmpty()) {
                String compact = usageRaw.replaceAll("\\s+", " ");
                if (compact.length() > 140) compact = compact.substring(0, 140) + "…";
                qs = QuotaSnapshot.unknown("agy usage --json: " + compact, "agy-cli");
            }
        }
        ProviderConnection connWithQuota = provisional.withQuota(qs);
        connectionStore.save(connWithQuota);
        renderProviders();

        Toast.makeText(this, "Verifying " + desc.title + "…", Toast.LENGTH_SHORT).show();
        agentRunner.testProviderConnection(connWithQuota, new OceanAgentRunner.ConnectionCallback() {
            @Override public void onSuccess() {
                ProviderConnection verified = new ProviderConnection(
                        connWithQuota.id, connWithQuota.providerId, connWithQuota.displayAccount,
                        connWithQuota.strategy, ConnectionStatus.CONNECTED,
                        connWithQuota.baseUrl, connWithQuota.selectedModel,
                        connWithQuota.credentialRef, connWithQuota.cliSessionRef,
                        connWithQuota.scopes, connWithQuota.expiresAtEpochMs,
                        connWithQuota.quota, connWithQuota.models,
                        System.currentTimeMillis()
                );
                connectionStore.save(verified);
                runOnUiThread(() -> {
                    Toast.makeText(ProvidersConnectActivity.this, desc.title + " verified and connected", Toast.LENGTH_SHORT).show();
                    renderProviders();
                });
            }

            @Override public void onFailure(String error) {
                ProviderConnection failed = new ProviderConnection(
                        connWithQuota.id, connWithQuota.providerId, connWithQuota.displayAccount,
                        connWithQuota.strategy, ConnectionStatus.NEEDS_REAUTH,
                        connWithQuota.baseUrl, connWithQuota.selectedModel,
                        connWithQuota.credentialRef, connWithQuota.cliSessionRef,
                        connWithQuota.scopes, connWithQuota.expiresAtEpochMs,
                        connWithQuota.quota, connWithQuota.models,
                        System.currentTimeMillis()
                );
                connectionStore.save(failed);
                runOnUiThread(() -> {
                    Toast.makeText(ProvidersConnectActivity.this, "Verification failed: " + error, Toast.LENGTH_LONG).show();
                    renderProviders();
                });
            }
        });
    }

    private OfficialCliAdapter resolveCliAdapter(String providerId) {
        if (isAntigravityFamily(providerId)) return antigravityCli;
        if (ProviderRegistry.ID_KIMI.equals(providerId)) return kimiCli;
        if (ProviderRegistry.ID_ANTHROPIC.equals(providerId)) return claudeCli;
        if (ProviderRegistry.ID_OPENAI.equals(providerId)) return codexCli;
        return null;
    }

    private static boolean isAntigravityFamily(@Nullable String providerId) {
        return ProviderRegistry.ID_ANTIGRAVITY.equals(providerId)
                || ProviderRegistry.ID_ANTIGRAVITY_IDE.equals(providerId)
                || ProviderRegistry.ID_ANTIGRAVITY_20.equals(providerId);
    }

    private void handleSavedSessionPrefillIntent(@Nullable Intent intent) {
        if (intent == null) return;
        String savedId = intent.getStringExtra(EXTRA_PREFILL_SAVED_SESSION_ID);
        if (savedId == null || savedId.trim().isEmpty()) return;
        intent.removeExtra(EXTRA_PREFILL_SAVED_SESSION_ID);
        BrowserCookieVaultStore.SavedEntry entry = BrowserCookieVaultStore.findById(this, savedId);
        if (entry == null) {
            Toast.makeText(this, "Saved browser session was deleted or unavailable.", Toast.LENGTH_SHORT).show();
            return;
        }
        // Check if saved domain matches an existing provider template first
        for (ProviderTemplateRegistry.Template tmpl : ProviderTemplateRegistry.all(this)) {
            if (isAntigravityFamily(tmpl.id)) continue;
            if ((!tmpl.loginUrl.isEmpty() && BrowserCookieVaultStore.hostsMatch(entry.domain, tmpl.loginUrl))
                    || (!tmpl.cookieApiBaseUrl.isEmpty() && BrowserCookieVaultStore.hostsMatch(entry.domain, tmpl.cookieApiBaseUrl))
                    || (!tmpl.verifyUrlCookie.isEmpty() && BrowserCookieVaultStore.hostsMatch(entry.domain, tmpl.verifyUrlCookie))) {
                ProviderDescriptor desc = ProviderRegistry.find(tmpl.id);
                if (desc != null) {
                    showProviderBottomSheet(desc);
                    return;
                }
            }
        }
        showAddCustomConnectionDialog(entry);
    }

    private void connectWithSavedBrowserSession(ProviderDescriptor desc,
                                                @Nullable ProviderTemplateRegistry.Template tmpl,
                                                BrowserCookieVaultStore.SavedEntry saved) {
        String decrypted = BrowserCookieVaultStore.getDecryptedCookie(this, saved.id);
        if (decrypted == null || decrypted.trim().isEmpty()) {
            Toast.makeText(this, "Saved session unavailable or Keystore locked.", Toast.LENGTH_LONG).show();
            return;
        }
        boolean hasTemplateCookieVerify = tmpl != null && !tmpl.verifyUrlCookie.isEmpty();
        if (tmpl != null && tmpl.verifyUrlCookie.isEmpty() && !tmpl.verifyUrlBearer.isEmpty()) {
            String hint = "groq".equalsIgnoreCase(tmpl.id)
                    ? "Groq requires a gsk_… API key from console.groq.com/keys (browser cookies cannot verify api.groq.com). Use API Key mode instead."
                    : tmpl.name + " requires a Bearer / API Token rather than browser cookies. Use API Key mode instead.";
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show();
            showApiKeyDialog(desc, null);
            return;
        }
        final String verifyTarget = hasTemplateCookieVerify
                ? tmpl.verifyUrlCookie
                : (!saved.currentUrl.isEmpty() ? saved.currentUrl : saved.origin);
        final String apiBase = hasTemplateCookieVerify
                ? tmpl.baseUrlFor(true)
                : (!saved.currentUrl.isEmpty() ? saved.currentUrl : saved.origin);
        final String jsonKey = hasTemplateCookieVerify ? tmpl.verifyJsonKey : "";
        final String htmlMarker = hasTemplateCookieVerify ? tmpl.verifyHtmlMarker : "";
        final boolean mirrorOptIn = OceanAuthJsonStore.isCookieMirrorEnabled(this);

        Toast.makeText(this, "Verifying saved session for " + saved.domain + "…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            SessionCookieFallback.VerifyResult vr = SessionCookieFallback.verifyLive(
                    verifyTarget, decrypted,
                    ProviderTemplateRegistry.VERIFY_COOKIE_SESSION,
                    jsonKey, htmlMarker);
            runOnUiThread(() -> {
                if (!vr.ok) {
                    OceanModal.create(this)
                            .setTitle(desc.title + " · Saved Session Rejected")
                            .setExplanation("The saved browser session for " + saved.domain + " could not be verified live against " + verifyTarget + ".")
                            .setInlineError(vr.message)
                            .setPositiveButton("Open Built-In WebView", v -> {
                                if (tmpl != null && !tmpl.loginUrl.isEmpty()) {
                                    launchBuiltInWebViewAuth(tmpl);
                                } else {
                                    showAddCustomConnectionDialog(saved);
                                }
                            })
                            .setNegativeButton("Dismiss", null)
                            .show();
                    return;
                }
                try {
                    SessionCookieFallback.saveEncryptedConnection(
                            this, desc.id, desc.title, apiBase, verifyTarget, decrypted,
                            ProviderTemplateRegistry.VERIFY_COOKIE_SESSION, mirrorOptIn);
                    Toast.makeText(this, desc.title + " connected via saved browser session", Toast.LENGTH_SHORT).show();
                    renderProviders();
                    OceanMcpHostService.notifyToolsChanged();
                } catch (SecurityException se) {
                    Toast.makeText(this, "Keystore unavailable (fail-closed): " + se.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }, "ocean-saved-session-template-verify").start();
    }

    // ==========================================
    // Strategy Execution: API Key & Local
    // ==========================================

    private void showApiKeyDialog(ProviderDescriptor desc, ProviderConnection existing) {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * density);
        layout.setPadding(pad, pad, pad, pad);

        String currentModel = existing != null ? existing.selectedModel : desc.defaultModel;
        String currentBase = existing != null ? existing.baseUrl : desc.defaultBaseUrl;

        Field modelField = field("Model ID", currentModel);
        layout.addView(modelField.container);

        Field keyField = field("API Key", "");
        keyField.input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyField.input.setHint(desc.credentialHint);
        layout.addView(keyField.container);

        Field baseField = field("API Base URL", currentBase);
        layout.addView(baseField.container);

        OceanModal.create(this)
                .setTitle(desc.title + " Configuration")
                .setExplanation("Enter your API key and configuration settings. Secrets are encrypted locally in CredentialVault.")
                .setCustomView(layout)
                .setPositiveButton("Save & Connect", v -> {
                    String model = modelField.input.getText().toString().trim();
                    String key = keyField.input.getText().toString().trim();
                    String base = baseField.input.getText().toString().trim();

                    // Preflight validation
                    AuthPreflight.PreflightResult preflight = AuthPreflight.validateApiKeyConfig(desc.id, model, key, base);
                    if (!preflight.passed) {
                        Toast.makeText(this, preflight.errorMessage, Toast.LENGTH_LONG).show();
                        return;
                    }

                    // Save secret into CredentialVault
                    String credentialRef = credentialVault.store(key);
                    String connId = existing != null ? existing.id : UUID.randomUUID().toString();

                    ProviderConnection conn = new ProviderConnection(
                            connId,
                            desc.id,
                            maskKey(key),
                            AuthStrategy.API_KEY,
                            ConnectionStatus.CONNECTED,
                            base,
                            model,
                            credentialRef,
                            null,
                            null,
                            null,
                            QuotaSnapshot.unknown("Pay-as-you-go API", "api-header"),
                            null,
                            System.currentTimeMillis()
                    );
                    connectionStore.save(conn);
                    new OceanAuthJsonStore(this).sync();
                    OceanMcpHostService.notifyToolsChanged();

                    // Sync to BYOK manager for backward compatibility
                    try {
                        String byokId = desc.id;
                        if (!OceanByokManager.PROVIDER_GOOGLE.equals(byokId)
                                && !OceanByokManager.PROVIDER_ANTHROPIC.equals(byokId)
                                && !OceanByokManager.PROVIDER_OPENAI.equals(byokId)) {
                            byokId = OceanByokManager.PROVIDER_CUSTOM;
                        }
                        byokManager.saveConfig(byokId, model, key, base);
                    } catch (Exception ignored) {}

                    Toast.makeText(this, desc.title + " configured", Toast.LENGTH_SHORT).show();
                    renderProviders();

                    // Background test
                    testConnection(desc, conn);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showDirectConnectFlow(ProviderDescriptor desc) {
        if (desc.supports(AuthStrategy.GATEWAY)) { showGatewayFlow(desc); return; }
        authOrchestrator.startDirectConnect(desc, new AuthOrchestrator.AuthFlowCallback() {
            @Override
            public void onRiskWarningRequired(String title, String message, Runnable onProceed) {
                runOnUiThread(() -> OceanModal.create(ProvidersConnectActivity.this)
                        .setTitle(title)
                        .setExplanation(message)
                        .setPositiveButton("Proceed Anyway", v -> onProceed.run())
                        .setNegativeButton("Cancel", null)
                        .show());
            }

            @Override
            public void onDeviceCodeReceived(String userCode, String verificationUrl, int expiresInSeconds) {
                runOnUiThread(() -> showDeviceCodeDialog(desc, userCode, verificationUrl, expiresInSeconds));
            }

            @Override
            public void onBrowserLaunchRequired(String authUrl) {
                runOnUiThread(() -> launchInOceanOAuthBrowser(authUrl, desc.title, null));
            }

            @Override
            public void onSuccess(ProviderConnection connection) {
                runOnUiThread(() -> {
                    Toast.makeText(ProvidersConnectActivity.this, desc.title + " connected successfully", Toast.LENGTH_SHORT).show();
                    renderProviders();
                });
            }

            @Override
            public void onFailure(String error) {
                runOnUiThread(() -> {
                    OceanModal.create(ProvidersConnectActivity.this)
                            .setTitle(desc.title + " · Direct Connect")
                            .setExplanation("Direct connect could not be completed. You can retry with official OAuth/API key, or use the encrypted manual login-cookie fallback.")
                            .setInlineError(error)
                            .setDetailsText(error)
                            .setPositiveButton("WebView Login / Fallback", v -> {
                                ProviderTemplateRegistry.Template t = ProviderTemplateRegistry.find(ProvidersConnectActivity.this, desc.id);
                                SessionCookieFallback.showDialog(
                                        ProvidersConnectActivity.this,
                                        desc.id,
                                        desc.title,
                                        t != null ? t.loginUrl : null,
                                        t != null ? t.verifyUrlCookie : null,
                                        () -> {
                                            renderProviders();
                                            OceanMcpHostService.notifyToolsChanged();
                                        });
                            })
                            .setNegativeButton("Dismiss", null)
                            .show();
                });
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingOAuthIntent(intent);
        handleSavedSessionPrefillIntent(intent);
    }

    private void handleIncomingOAuthIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        if (OceanGatewayManager.get(this).acceptReturn(data)) return;
        boolean isOceanCallback = "ocean".equalsIgnoreCase(data.getScheme()) && "auth".equalsIgnoreCase(data.getHost());
        boolean isStudioCallback = "studio.ocean.app".equalsIgnoreCase(data.getScheme()) && "oauth".equalsIgnoreCase(data.getHost());
        boolean isLoopbackCallback = "http".equalsIgnoreCase(data.getScheme())
                && ("127.0.0.1".equals(data.getHost()) || "localhost".equals(data.getHost()))
                && "/callback".equals(data.getPath());
        if (!isOceanCallback && !isStudioCallback && !isLoopbackCallback) return;

        Toast.makeText(this, "Verifying account authorization…", Toast.LENGTH_SHORT).show();
        authOrchestrator.handleCallback(data, new AuthOrchestrator.AuthFlowCallback() {
            @Override public void onRiskWarningRequired(String title, String message, Runnable onProceed) {}
            @Override public void onDeviceCodeReceived(String userCode, String verificationUrl, int expiresInSeconds) {}
            @Override public void onBrowserLaunchRequired(String authUrl) {}
            @Override public void onSuccess(ProviderConnection connection) {
                runOnUiThread(() -> {
                    Toast.makeText(ProvidersConnectActivity.this, "Connected account successfully verified", Toast.LENGTH_LONG).show();
                    renderProviders();
                    OceanMcpHostService.notifyToolsChanged();
                });
            }
            @Override public void onFailure(String error) {
                runOnUiThread(() -> {
                    OceanModal.create(ProvidersConnectActivity.this)
                            .setTitle("Authentication Failed")
                            .setExplanation("Could not complete authorization handshake.")
                            .setInlineError(error)
                            .setPositiveButton("Dismiss", null)
                            .show();
                });
            }
        });
    }

    private void showDeviceCodeDialog(ProviderDescriptor desc, String userCode, String verificationUrl, int expiresInSeconds) {
        Dialog[] dialogHolder = new Dialog[1];
        AtomicBoolean canceled = new AtomicBoolean(false);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        TextView info = new TextView(this);
        info.setText("1. Open the verification page in Ocean Browser.\n2. Confirm the authorization code shown below:\n");
        info.setTextColor(getColor(R.color.ocean_text_primary));
        info.setTextSize(14f);
        layout.addView(info);

        TextView codeView = new TextView(this);
        codeView.setText(userCode);
        codeView.setTextSize(24f);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setTextColor(getColor(R.color.ocean_ink));
        codeView.setGravity(Gravity.CENTER);
        codeView.setPadding(0, pad / 2, 0, pad);
        layout.addView(codeView);

        ProgressBar spinner = new ProgressBar(this);
        layout.addView(spinner);

        TextView pollingText = new TextView(this);
        pollingText.setText("Waiting for provider authorization…");
        pollingText.setTextColor(getColor(R.color.ocean_muted));
        pollingText.setTextSize(12f);
        pollingText.setGravity(Gravity.CENTER);
        layout.addView(pollingText);

        dialogHolder[0] = OceanModal.create(this)
                .setTitle(desc.title + " · Device Authorization")
                .setExplanation("Confirm authorization inside Ocean Browser.")
                .setCustomView(layout)
                .setPositiveButton("Open Ocean Browser", v -> launchInOceanOAuthBrowser(verificationUrl, desc.title, null))
                .setNegativeButton("Cancel", v -> {
                    canceled.set(true);
                })
                .show();

        dialogHolder[0].setOnDismissListener(d -> canceled.set(true));

        new Thread(() -> {
            int maxAttempts = Math.max(1, expiresInSeconds / 5);
            for (int i = 0; i < maxAttempts; i++) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
                if (canceled.get()) return;
            }
            if (!canceled.get()) {
                runOnUiThread(() -> {
                    if (dialogHolder[0] != null && dialogHolder[0].isShowing()) {
                        dialogHolder[0].dismiss();
                        Toast.makeText(ProvidersConnectActivity.this, "Device code expired. Please try again.", Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    private void confirmDisconnect(ProviderDescriptor desc, ProviderConnection conn) {
        OceanModal.create(this)
                .setTitle("Disconnect " + desc.title)
                .setExplanation("Are you sure you want to disconnect? All local credentials and tokens will be permanently erased.")
                .setPositiveButton("Disconnect", v -> {
                    if (conn.strategy == AuthStrategy.GATEWAY) {
                        OceanGatewayManager.get(this).disconnect(conn,
                                () -> runOnUiThread(this::renderProviders), gatewayListener(null, null, null, null));
                        return;
                    }
                    connectionStore.delete(conn.id);
                    if (conn.credentialRef != null) {
                        credentialVault.delete(conn.credentialRef);
                    }
                    credentialVault.deleteRecord(desc.id);
                    new OceanAuthJsonStore(this).sync();
                    OceanMcpHostService.notifyToolsChanged();
                    Toast.makeText(this, desc.title + " disconnected", Toast.LENGTH_SHORT).show();
                    renderProviders();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showGatewayFlow(ProviderDescriptor descriptor) {
        float density = getResources().getDisplayMetrics().density;
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundResource(R.drawable.bottom_sheet_background);
        int pad = (int) (20 * density);
        layout.setPadding(pad, (int) (12 * density), pad, (int) (24 * density));

        View handle = new View(this);
        handle.setBackgroundResource(R.drawable.bottom_sheet_handle);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams((int) (36 * density), (int) (4 * density));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = (int) (14 * density);
        layout.addView(handle, hLp);

        TextView title = new TextView(this);
        title.setText(descriptor == null ? "Ocean Gateway" : "Connect " + descriptor.title);
        title.setTextColor(getColor(R.color.ocean_ink));
        title.setTextSize(18f);
        title.setTypeface(null, Typeface.BOLD);
        layout.addView(title);

        ProgressBar spinner = new ProgressBar(this);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spLp.topMargin = (int) (12 * density);
        layout.addView(spinner, spLp);

        TextView status = new TextView(this);
        status.setText("Preparing the local runtime…");
        status.setTextColor(getColor(R.color.ocean_muted));
        status.setTextSize(13f);
        status.setPadding(0, (int) (12 * density), 0, (int) (12 * density));
        layout.addView(status);

        // Collapsible BYO OAuth Client ID / Client Secret override (OmniRoute-style, sealed via POST body)
        LinearLayout clientOverrideBox = new LinearLayout(this);
        clientOverrideBox.setOrientation(LinearLayout.VERTICAL);
        clientOverrideBox.setVisibility(View.GONE);
        String savedCid = descriptor == null ? "" : (credentialVault.retrieve("oauth_cid_" + descriptor.id) == null ? "" : credentialVault.retrieve("oauth_cid_" + descriptor.id));
        String savedCsec = descriptor == null ? "" : (credentialVault.retrieve("oauth_csec_" + descriptor.id) == null ? "" : credentialVault.retrieve("oauth_csec_" + descriptor.id));
        Field clientIdField = field("Client ID (optional — overrides default)", savedCid);
        clientIdField.input.setHint("e.g. 123456-abc.apps.googleusercontent.com");
        Field clientSecretField = field("Client Secret (optional — stored encrypted)", savedCsec);
        clientSecretField.input.setHint("Leave blank to use default registration");
        clientSecretField.input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Field scopeField = field("Scopes (optional)", "");
        scopeField.input.setHint("Leave blank for default provider scopes");
        clientOverrideBox.addView(clientIdField.container);
        clientOverrideBox.addView(clientSecretField.container);
        clientOverrideBox.addView(scopeField.container);
        Button applyOverrideBtn = createPrimaryButton("Apply & Sign In with These Credentials", density);
        applyOverrideBtn.setVisibility(descriptor != null ? View.VISIBLE : View.GONE);
        clientOverrideBox.addView(applyOverrideBtn);
        Button toggleOverrideBtn = createSecondaryButton("OAuth Client ID / Secret (Optional) ▾", density);
        toggleOverrideBtn.setVisibility(descriptor != null ? View.VISIBLE : View.GONE);
        toggleOverrideBtn.setOnClickListener(v -> {
            boolean show = clientOverrideBox.getVisibility() != View.VISIBLE;
            clientOverrideBox.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleOverrideBtn.setText(show ? "OAuth Client ID / Secret (Optional) ▴" : "OAuth Client ID / Secret (Optional) ▾");
        });
        layout.addView(toggleOverrideBtn);
        layout.addView(clientOverrideBox);

        // Step 1 action row: Open inside Ocean Browser + Copy URL + optional external fallback
        LinearLayout browserActionBox = new LinearLayout(this);
        browserActionBox.setOrientation(LinearLayout.VERTICAL);
        browserActionBox.setVisibility(View.GONE);
        Button openInAppBtn = createPrimaryButton("Open Login in Ocean Browser", density);
        Button copyAuthUrlBtn = createSecondaryButton("Copy Authorization URL", density);
        Button openExternalBtn = createSecondaryButton("Fallback: Open External Browser", density);
        browserActionBox.addView(openInAppBtn);
        browserActionBox.addView(copyAuthUrlBtn);
        browserActionBox.addView(openExternalBtn);
        layout.addView(browserActionBox);

        // Step 2: Auto-captured callback OR manual Paste Redirect URL / code#state (OmniRoute-style)
        LinearLayout pasteBox = new LinearLayout(this);
        pasteBox.setOrientation(LinearLayout.VERTICAL);
        pasteBox.setVisibility(descriptor != null ? View.VISIBLE : View.GONE);
        Field pasteRedirectField = field("Step 2: Callback URL or code#state", "");
        pasteRedirectField.input.setHint("http://127.0.0.1:<port>/callback?code=...&state=... or code#state");
        pasteBox.addView(pasteRedirectField.container);
        Button finishRedirectBtn = createSecondaryButton("Connect with Callback URL / Code", density);
        pasteBox.addView(finishRedirectBtn);
        layout.addView(pasteBox);

        LinearLayout recoveryBox = new LinearLayout(this);
        recoveryBox.setOrientation(LinearLayout.VERTICAL);
        recoveryBox.setVisibility(View.GONE);
        layout.addView(recoveryBox);

        Button retry = createPrimaryButton("Retry", density);
        retry.setVisibility(View.GONE);
        layout.addView(retry);

        scroll.addView(layout);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(scroll);
        retry.setOnClickListener(v -> { dialog.dismiss(); showGatewayFlow(descriptor); });
        dialog.setOnCancelListener(v -> OceanGatewayManager.get(this).cancelAuthorization());
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        final String[] lastAuthUrl = {""};
        OceanGatewayManager.Listener listener = gatewayListener(dialog, status, spinner, retry, recoveryBox,
                browserActionBox, openInAppBtn, copyAuthUrlBtn, openExternalBtn, lastAuthUrl, pasteRedirectField, descriptor, density);
        finishRedirectBtn.setOnClickListener(v -> {
            String raw = pasteRedirectField.input.getText().toString();
            spinner.setVisibility(View.VISIBLE);
            status.setText("Completing OAuth token exchange from callback / code…");
            OceanGatewayManager.get(this).submitManualCallback(raw, listener);
        });
        Runnable startGatewayAuth = () -> {
            if (descriptor == null) {
                OceanGatewayManager.get(this).installAndStart(listener);
                return;
            }
            String cid = clientIdField.input.getText().toString().trim();
            String csec = clientSecretField.input.getText().toString().trim();
            String sc = scopeField.input.getText().toString().trim();
            if (credentialVault.isAvailable()) {
                if (!cid.isEmpty()) credentialVault.store("oauth_cid_" + descriptor.id, cid);
                else credentialVault.delete("oauth_cid_" + descriptor.id);
                if (!csec.isEmpty()) credentialVault.store("oauth_csec_" + descriptor.id, csec);
                else credentialVault.delete("oauth_csec_" + descriptor.id);
            }
            OceanGatewayManager.get(this).connect(descriptor, cid.isEmpty() ? null : cid, csec.isEmpty() ? null : csec, sc.isEmpty() ? null : sc, listener);
        };
        applyOverrideBtn.setOnClickListener(v -> {
            spinner.setVisibility(View.VISIBLE);
            retry.setVisibility(View.GONE);
            recoveryBox.setVisibility(View.GONE);
            status.setText("Restarting OAuth authorization with your client credentials…");
            OceanGatewayManager.get(this).cancelAuthorization();
            startGatewayAuth.run();
        });
        startGatewayAuth.run();
    }

    private void launchInOceanOAuthBrowser(@NonNull String url, @NonNull String label,
                                           @Nullable java.util.function.Consumer<String> onCallback) {
        try {
            pendingOAuthCallback = onCallback;
            Intent intent = new Intent(this, studio.ocean.app.browser.BrowserActivity.class);
            intent.putExtra(studio.ocean.app.browser.BrowserActivity.EXTRA_INITIAL_URL, url);
            intent.putExtra(studio.ocean.app.browser.BrowserActivity.EXTRA_OAUTH_REDIRECT_MODE, true);
            intent.putExtra(studio.ocean.app.browser.BrowserActivity.EXTRA_OAUTH_LABEL, label);
            oauthBrowserLauncher.launch(intent);
        } catch (Exception e) {
            pendingOAuthCallback = null;
            Toast.makeText(this, "Could not open Ocean Browser: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Nullable
    private static String extractSafeHttpsUrl(@Nullable String text) {
        if (text == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:validation_url|appeal_url|verification_url|url)=(https://[^\\s\\];\"']+)").matcher(text);
        if (m.find()) return m.group(1);
        return null;
    }

    private OceanGatewayManager.Listener gatewayListener(Dialog dialog, TextView status, ProgressBar spinner, Button retry) {
        return gatewayListener(dialog, status, spinner, retry, null, null, null, null, null, null, null, null, 2f);
    }

    private OceanGatewayManager.Listener gatewayListener(Dialog dialog, TextView status, ProgressBar spinner,
                                                         Button retry, @Nullable LinearLayout recoveryBox,
                                                         @Nullable LinearLayout browserActionBox,
                                                         @Nullable Button openInAppBtn,
                                                         @Nullable Button copyAuthUrlBtn,
                                                         @Nullable Button openExternalBtn,
                                                         @Nullable String[] lastAuthUrl,
                                                         @Nullable Field pasteRedirectField,
                                                         @Nullable ProviderDescriptor descriptor, float density) {
        return new OceanGatewayManager.Listener() {
            @Override public void progress(String message) { runOnUiThread(() -> {
                if (status != null) status.setText(message);
                if (message.startsWith("Ocean gateway is running") && spinner != null) spinner.setVisibility(View.GONE);
            }); }
            @Override public void authorize(String url) { runOnUiThread(() -> {
                if (lastAuthUrl != null) lastAuthUrl[0] = url;
                java.util.function.Consumer<String> cbConsumer = capturedUrl -> {
                    if (pasteRedirectField != null) pasteRedirectField.input.setText(capturedUrl);
                    if (spinner != null) spinner.setVisibility(View.VISIBLE);
                    if (status != null) status.setText("Callback captured inside Ocean Browser — exchanging token & checking models…");
                    OceanGatewayManager.get(ProvidersConnectActivity.this).submitManualCallback(capturedUrl, this);
                };
                if (browserActionBox != null) browserActionBox.setVisibility(View.VISIBLE);
                if (openInAppBtn != null) {
                    openInAppBtn.setOnClickListener(v -> launchInOceanOAuthBrowser(url,
                            descriptor != null ? descriptor.title : "Ocean Gateway", cbConsumer));
                }
                if (copyAuthUrlBtn != null) {
                    copyAuthUrlBtn.setOnClickListener(v -> copyToClipboard("Authorization URL", url));
                }
                if (openExternalBtn != null) {
                    openExternalBtn.setOnClickListener(v -> {
                        try {
                            new androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build()
                                    .launchUrl(ProvidersConnectActivity.this, Uri.parse(url));
                        } catch (Exception error) {
                            Toast.makeText(ProvidersConnectActivity.this, "External browser failed: " + error.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                }
                // Default: open directly inside Ocean's OWN built-in BrowserActivity (no external browser).
                launchInOceanOAuthBrowser(url, descriptor != null ? descriptor.title : "Ocean Gateway", cbConsumer);
            }); }
            @Override public void connected(ProviderConnection connection) { runOnUiThread(() -> {
                if (dialog != null) dialog.dismiss();
                studio.ocean.app.models.local.LocalModelManager.getInstance(ProvidersConnectActivity.this).setLocalOverrideEnabled(false);
                renderProviders();
                Toast.makeText(ProvidersConnectActivity.this, connection.displayAccount + " connected · " + connection.selectedModel, Toast.LENGTH_LONG).show();
            }); }
            @Override public void failed(String message) { runOnUiThread(() -> {
                if (spinner != null) spinner.setVisibility(View.GONE);
                String safeVerifyUrl = extractSafeHttpsUrl(message);
                boolean is403 = message != null && message.contains("HTTP 403");
                boolean isProvision503 = message != null
                        && (message.contains("503") || message.toLowerCase(java.util.Locale.ROOT).contains("provisioning"));
                if (status != null) {
                    if (safeVerifyUrl != null) {
                        status.setText("Google requires account verification before API access is allowed:\n\n" + message);
                    } else if (isProvision503) {
                        status.setText("Google Cloud Code Assist returned HTTP 503 (project provisioning incomplete on this account).\n\n"
                                + "Retry with the ANTIGRAVITY profile, or expand OAuth Client ID / Secret above to use your own Google OAuth client:\n\n"
                                + message);
                    } else if (is403) {
                        status.setText("Upstream returned HTTP 403. See exact provider detail below:\n\n" + message);
                    } else {
                        status.setText(message);
                    }
                } else {
                    Toast.makeText(ProvidersConnectActivity.this, message, Toast.LENGTH_LONG).show();
                }
                if (recoveryBox != null && dialog != null) {
                    recoveryBox.removeAllViews();
                    if (safeVerifyUrl != null) {
                        recoveryBox.setVisibility(View.VISIBLE);
                        Button verifyBtn = createPrimaryButton("Verify Account in Ocean Browser", density);
                        verifyBtn.setOnClickListener(v -> launchInOceanOAuthBrowser(safeVerifyUrl, "Account Verification", null));
                        recoveryBox.addView(verifyBtn);
                    } else if (is403 || isProvision503) {
                        recoveryBox.setVisibility(View.VISIBLE);
                        Button keyRecovery = createSecondaryButton("Optional: Gemini API Key (Google AI Studio)", density);
                        keyRecovery.setOnClickListener(v -> {
                            dialog.dismiss();
                            ProviderDescriptor geminiDesc = ProviderRegistry.find(ProviderRegistry.ID_GOOGLE);
                            showApiKeyDialog(geminiDesc != null ? geminiDesc : descriptor, null);
                        });
                        recoveryBox.addView(keyRecovery);
                    } else {
                        recoveryBox.setVisibility(View.GONE);
                    }
                }
                if (retry != null) retry.setVisibility(View.VISIBLE);
            }); }
        };
    }

    private void testConnection(ProviderDescriptor desc, ProviderConnection conn) {
        Toast.makeText(this, "Testing connection to " + desc.title + "…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            if (conn != null) {
                agentRunner.testProviderConnection(conn, new OceanAgentRunner.ConnectionCallback() {
                    @Override public void onSuccess() {
                        runOnUiThread(() -> Toast.makeText(ProvidersConnectActivity.this,
                                desc.title + " connection verified", Toast.LENGTH_SHORT).show());
                    }
                    @Override public void onFailure(String error) {
                        runOnUiThread(() -> Toast.makeText(ProvidersConnectActivity.this,
                                "Connection failed: " + error, Toast.LENGTH_LONG).show());
                    }
                });
                return;
            }

            // Fallback for legacy BYOK connections
            agentRunner.testConnection(new OceanAgentRunner.ConnectionCallback() {
                @Override public void onSuccess() {
                    runOnUiThread(() -> Toast.makeText(ProvidersConnectActivity.this,
                            desc.title + " connection verified", Toast.LENGTH_SHORT).show());
                }
                @Override public void onFailure(String error) {
                    runOnUiThread(() -> Toast.makeText(ProvidersConnectActivity.this,
                            "Connection failed: " + error, Toast.LENGTH_LONG).show());
                }
            });
        }).start();
    }

    // ==========================================
    // UI Helpers
    // ==========================================

    private static final class Field {
        final LinearLayout container;
        final EditText input;
        Field(LinearLayout container, EditText input) { this.container = container; this.input = input; }
    }

    private Field field(String label, String value) {
        float density = getResources().getDisplayMetrics().density;
        TextView caption = new TextView(this);
        caption.setText(label);
        caption.setTextColor(getColor(R.color.ocean_ink));
        caption.setTypeface(null, Typeface.BOLD);
        caption.setTextSize(12f);
        caption.setPadding(0, (int) (10 * density), 0, (int) (4 * density));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(caption);

        EditText input = new EditText(this);
        input.setText(value);
        input.setSingleLine(true);
        input.setBackgroundResource(R.drawable.composer_background);
        input.setPadding((int) (12 * density), (int) (10 * density), (int) (12 * density), (int) (10 * density));
        wrap.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new Field(wrap, input);
    }

    private static String maskKey(String key) {
        if (key == null || key.length() <= 8) return "••••••••";
        return key.substring(0, 4) + "••••" + key.substring(key.length() - 4);
    }
}
