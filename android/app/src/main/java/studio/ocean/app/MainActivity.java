package studio.ocean.app;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.content.Intent;
import android.util.Patterns;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.style.UnderlineSpan;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.FrameLayout;
import android.graphics.Typeface;
import android.speech.RecognizerIntent;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import org.json.JSONArray;
import org.json.JSONObject;

/** Native auth and chat-first workspace. No WebView or browser bridge is involved. */
public class MainActivity extends AppCompatActivity {
    private enum AuthMode { SIGN_IN, SIGN_UP, FORGOT }
    private enum AuthState { LOADING, CONFIGURED_LOGGED_OUT, CONFIGURED_LOGGED_IN, DEV_BYPASS_LOGGED_IN, CONFIGURATION_MISSING, ERROR }
    private static final String PREFS="ocean_auth", TOKEN="id_token", EMAIL="email";
    private static final String RECENT_PREFS = "ocean_recent_chats";
    private static final String RECENT_KEY = "titles";
    private AuthClient authClient;
    private AuthOAuth authOAuth;
    private AuthMode authMode = AuthMode.SIGN_IN;
    private AuthState authState = AuthState.LOADING;
    private boolean developmentSession;
    private LinearLayout sidebar; private View agentControlsDrawer, backdrop; private boolean drawerOpen, agentControlsOpen;
    private AgentControlsPanel agentControlsPanel;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int loadingGeneration;
    private OceanByokManager byokManager;
    private OceanAgentRunner agentRunner;
    private FrameLayout contentFrame;
    private ScrollView chatScrollView;
    private LinearLayout chatMessagesLayout;
    private studio.ocean.app.render.RoboticEyeView roboticEyeView;
    private String selectedModelPreset = "auto";
    private ActivityResultLauncher<Intent> speechLauncher;
    private static final String[][] SLASH_COMMANDS = {
            {"/providers", "Manage AI providers & Direct Connect"},
            {"/local", "Manage on-device GGUF local models"},
            {"/browser", "Open Secure Private Browser"},
            {"/run", "Run a terminal command"},
            {"/terminal", "Open Ocean Terminal"},
            {"/new", "Start a fresh conversation"},
            {"/model", "Configure the active model & providers"},
            {"/mode", "Choose agent work or cost mode"},
            {"/cost", "Use fewer tokens and tool calls"},
            {"/work", "Use full agent capacity"},
            {"/plugins", "Manage connected tools"},
            {"/settings", "Open raw agent configuration drawer"},
            {"/skills", "Open skills in agent drawer"},
            {"/mcp", "Open MCP hub"},
            {"/mcp-server", "Start Remote HTTPS MCP Server"},
            {"/library", "Open Asset Library"},
            {"/viewport", "Open 2D / 3D Viewport"},
            {"/storage", "Grant /sdcard/Download access"},
            {"/function", "Create an HTTP function"},
            {"/forge", "Open Ocean Forge workspace"},
            {"/agents", "Open Agent Control Center (Multi-Agent & ToolMesh)"},
            {"/rostudio", "Open RoStudio (embedded Roblox/Luau engine)"},
            {"/screen", "Ask the agent to inspect this screen"},
            {"/files", "Ask the agent to work with files"}
    };

    private void safeClick(int id, View.OnClickListener l) {
        View v = findViewById(id);
        if (v != null) v.setOnClickListener(l);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        speechLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
            java.util.ArrayList<String> matches = result.getData().getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (matches == null || matches.isEmpty()) return;
            String spoken = matches.get(0);
            if (spoken == null || spoken.trim().isEmpty()) return;
            EditText prompt = findViewById(R.id.prompt);
            if (prompt == null) return;
            String existing = prompt.getText().toString();
            String next = existing.isEmpty() ? spoken.trim() : (existing.endsWith(" ") ? existing + spoken.trim() : existing + " " + spoken.trim());
            prompt.setText(next);
            prompt.setSelection(prompt.length());
            prompt.requestFocus();
        });
        try {
            studio.ocean.app.terminal.PreviousProcessExit.capture(this);
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "PreviousProcessExit capture failed", t);
        }
        try {
            getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
                @Override public void handleOnBackPressed() {
                    View slashMenu = findViewById(R.id.slash_menu);
                    if (agentControlsOpen) closeAgentControls();
                    else if (drawerOpen) closeDrawer();
                    else if (slashMenu != null && slashMenu.getVisibility() == View.VISIBLE) slashMenu.setVisibility(View.GONE);
                    else if (contentFrame != null && contentFrame.findViewWithTag("BYOK_VIEW") != null) closeByokPage();
                    else finish();
                }
            });
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "Back dispatcher callback failed", t);
        }
        authClient = new AuthClient(this);
        authOAuth = new AuthOAuth(this, authClient);
        showLoading(() -> {
            try {
                byokManager = new OceanByokManager(this);
                agentRunner = new OceanAgentRunner(this);
                if (getSharedPreferences(PREFS,MODE_PRIVATE).contains(TOKEN)) { authState=AuthState.CONFIGURED_LOGGED_IN; showMain(); }
                else { authState=authClient.configured()?AuthState.CONFIGURED_LOGGED_OUT:AuthState.CONFIGURATION_MISSING; showAuth(); }
            } catch (Throwable t) {
                android.util.Log.e("MainActivity", "Startup initialization failed", t);
                try { showAuth(); } catch (Throwable ignored) {}
            }
        });
    }

    @Override protected void onPause() {
        if (roboticEyeView != null) roboticEyeView.onPause();
        super.onPause();
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        try {
            if (roboticEyeView != null && roboticEyeView.getVisibility() == View.VISIBLE) {
                roboticEyeView.onResume();
            }
            CrashSurvival.showPending(this);
            if (agentControlsOpen) refreshAgentControlsSummary();
            updateTopModelChip();
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "onPostResume error", t);
        }
    }

    private void showLoading(Runnable destination) {
        final int generation=++loadingGeneration;
        try {
            setContentView(R.layout.activity_loading);
            View logo=findViewById(R.id.loading_logo), wordmark=findViewById(R.id.loading_wordmark);
            if (logo != null) logo.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(new DecelerateInterpolator()).start();
            if (wordmark != null) wordmark.animate().alpha(1f).setStartDelay(90).setDuration(260).start();
            int[] dots={R.id.loading_dot_one,R.id.loading_dot_two,R.id.loading_dot_three,R.id.loading_dot_four};
            Runnable pulse=new Runnable(){int index; public void run(){if(generation!=loadingGeneration)return; for(int i=0;i<dots.length;i++){View d=findViewById(dots[i]); if(d!=null) d.animate().alpha(i==index?0.9f:0.28f).scaleX(i==index?1.25f:1f).scaleY(i==index?1.25f:1f).setDuration(140).start();} index=(index+1)%dots.length; uiHandler.postDelayed(this,170);}};
            uiHandler.post(pulse);
            uiHandler.postDelayed(() -> {
                if(generation!=loadingGeneration)return;
                if (logo != null) logo.animate().alpha(0f).translationY(-4f).setDuration(180).start();
                if (wordmark != null) {
                    wordmark.animate().alpha(0f).setDuration(160).withEndAction(() -> { loadingGeneration++; destination.run(); }).start();
                } else {
                    loadingGeneration++; destination.run();
                }
            }, 550);
        } catch (Throwable t) {
            android.util.Log.w("MainActivity", "showLoading layout failed, proceeding immediately", t);
            destination.run();
        }
    }

    private void showAuth() {
        setContentView(R.layout.activity_auth);
        safeClick(R.id.auth_primary, v -> submitAuth());
        safeClick(R.id.forgot_password, v -> setAuthMode(AuthMode.FORGOT));
        safeClick(R.id.auth_switch, v -> setAuthMode(authMode == AuthMode.SIGN_IN ? AuthMode.SIGN_UP : AuthMode.SIGN_IN));
        safeClick(R.id.google_auth, v -> authOAuth.signInWithGoogle(oauthListener()));
        safeClick(R.id.github_auth, v -> authOAuth.signInWithGithub(oauthListener()));
        authOAuth.resumePending(oauthListener());
        View devIndicator = findViewById(R.id.dev_auth_indicator);
        if (devIndicator != null) devIndicator.setVisibility(devBypassAvailable()?View.VISIBLE:View.GONE);
        View devContinue = findViewById(R.id.dev_auth_continue);
        if (devContinue != null) {
            devContinue.setVisibility(devBypassAvailable()?View.VISIBLE:View.GONE);
            devContinue.setOnClickListener(v -> startDevelopmentSession());
        }
        setAuthMode(AuthMode.SIGN_IN);
    }

    private void setAuthMode(AuthMode mode) {
        authMode=mode; TextView title=findViewById(R.id.auth_title), subtitle=findViewById(R.id.auth_subtitle), toggle=findViewById(R.id.auth_switch), forgot=findViewById(R.id.forgot_password); Button primary=findViewById(R.id.auth_primary); View password=findViewById(R.id.auth_password), passwordLabel=findViewById(R.id.password_label), confirm=findViewById(R.id.auth_confirm), confirmLabel=findViewById(R.id.confirm_label), social=findViewById(R.id.social_buttons), divider=findViewById(R.id.auth_divider);
        boolean signup=mode==AuthMode.SIGN_UP, reset=mode==AuthMode.FORGOT;
        if (title != null) title.setText(reset?R.string.reset_password:signup?R.string.create_account:R.string.welcome_back);
        if (subtitle != null) subtitle.setText(reset?R.string.reset_subtitle:signup?R.string.signup_subtitle:R.string.auth_subtitle);
        if (primary != null) primary.setText(reset?R.string.send_reset:signup?R.string.sign_up:R.string.sign_in);
        if (toggle != null) toggle.setText(reset?R.string.back_to_signin:signup?R.string.have_account_signin:R.string.no_account_signup);
        if (password != null) password.setVisibility(reset?View.GONE:View.VISIBLE);
        if (passwordLabel != null) passwordLabel.setVisibility(reset?View.GONE:View.VISIBLE);
        if (confirm != null) confirm.setVisibility(signup?View.VISIBLE:View.GONE);
        if (confirmLabel != null) confirmLabel.setVisibility(signup?View.VISIBLE:View.GONE);
        if (forgot != null) forgot.setVisibility(mode==AuthMode.SIGN_IN?View.VISIBLE:View.GONE);
        if (social != null) social.setVisibility(reset?View.GONE:View.VISIBLE);
        if (divider != null) divider.setVisibility(reset?View.GONE:View.VISIBLE);
        View authStatus = findViewById(R.id.auth_status);
        if (authStatus != null) authStatus.setVisibility(View.GONE);
        View authErrorPanel = findViewById(R.id.auth_error_panel);
        if (authErrorPanel != null) authErrorPanel.setVisibility(View.GONE);
        String footer=getString(reset?R.string.back_to_signin:signup?R.string.have_account_signin:R.string.no_account_signup); String action=reset?footer:(signup?"Sign in":"Sign up"); SpannableString footerText=new SpannableString(footer); int actionStart=footer.lastIndexOf(action);
        if (actionStart >= 0 && toggle != null) {
            footerText.setSpan(new UnderlineSpan(),actionStart,footer.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            toggle.setText(footerText);
        }
        View p1 = findViewById(R.id.progress_one), p2 = findViewById(R.id.progress_two), p3 = findViewById(R.id.progress_three);
        if (p1 != null) p1.setBackgroundResource(R.drawable.progress_active);
        if (p2 != null) p2.setBackgroundResource(signup?R.drawable.progress_active:R.drawable.progress_inactive);
        if (p3 != null) p3.setBackgroundResource(R.drawable.progress_inactive);
        if (title != null) {
            title.setAlpha(0f); title.setTranslationY(10f); title.animate().alpha(1f).translationY(0f).setDuration(240).start();
        }
    }

    private void submitAuth() {
        EditText emailView=findViewById(R.id.auth_email), passwordView=findViewById(R.id.auth_password), confirmView=findViewById(R.id.auth_confirm);
        String email = emailView != null ? emailView.getText().toString().trim() : "";
        String password = passwordView != null ? passwordView.getText().toString() : "";
        if (!authClient.configured() && devBypassAvailable() && authMode==AuthMode.SIGN_IN && !email.isEmpty() && !password.isEmpty()) { startDevelopmentSession(); return; }
        if (!Patterns.EMAIL_ADDRESS.matcher(email).matches()) { showAuthStatus(getString(R.string.invalid_email),false); return; }
        if (!authClient.configured()) { authState=AuthState.CONFIGURATION_MISSING; showAuthStatus(getString(R.string.auth_unavailable),false); return; }
        if (authMode==AuthMode.SIGN_UP && confirmView != null && !password.equals(confirmView.getText().toString())) { showAuthStatus(getString(R.string.password_mismatch),false); return; }
        if (authMode!=AuthMode.FORGOT && password.length()<6) { showAuthStatus(getString(R.string.password_short),false); return; }
        setAuthBusy(true);
        AuthClient.Callback callback=result -> runOnUiThread(() -> { setAuthBusy(false); if (!result.success) { authState=AuthState.ERROR; showAuthStatus(result.message==null?getString(R.string.request_failed):result.message,false); return; } if (authMode==AuthMode.FORGOT) { showAuthStatus(getString(R.string.reset_sent),true); return; } authState=AuthState.CONFIGURED_LOGGED_IN; getSharedPreferences(PREFS,MODE_PRIVATE).edit().putString(TOKEN,result.token).putString(EMAIL,result.email).apply(); showLoading(this::showMain); });
        if (authMode==AuthMode.FORGOT) authClient.reset(email,callback); else authClient.signIn(email,password,authMode==AuthMode.SIGN_UP,callback);
    }

    private AuthOAuth.Listener oauthListener() {
        return new AuthOAuth.Listener() {
            @Override public void onSuccess(String token, String email) {
                authState = AuthState.CONFIGURED_LOGGED_IN;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(TOKEN, token).putString(EMAIL, email).apply();
                showLoading(MainActivity.this::showMain);
            }
            @Override public void onFailure(String message) {
                authState = AuthState.ERROR;
                showAuthStatus(getString(R.string.auth_error_title), message, null, false);
            }
            @Override public void onFailure(String title, String message, String details) {
                authState = AuthState.ERROR;
                showAuthStatus(title, message, details, false);
            }
        };
    }

    private void setAuthBusy(boolean busy) { AuthOAuth.ViewHelper.setAuthBusy(this, busy); }
    private void showAuthStatus(String message, boolean success) {
        showAuthStatus(success ? null : getString(R.string.auth_error_title), message, null, success);
    }

    private void showAuthStatus(String title, String message, String details, boolean success) {
        View panel = findViewById(R.id.auth_error_panel);
        TextView titleView = findViewById(R.id.auth_error_title);
        TextView msgView = findViewById(R.id.auth_error_message);
        TextView toggleView = findViewById(R.id.auth_error_toggle_details);
        TextView detailsView = findViewById(R.id.auth_error_details);

        if (panel != null && titleView != null && msgView != null) {
            titleView.setText(title == null ? "" : title);
            titleView.setVisibility(title != null && !title.isEmpty() ? View.VISIBLE : View.GONE);
            msgView.setText(message == null ? "" : message);
            if (details != null && !details.isEmpty() && BuildConfig.DEBUG) {
                detailsView.setText(details);
                toggleView.setVisibility(View.VISIBLE);
                toggleView.setOnClickListener(v -> {
                    boolean visible = detailsView.getVisibility() == View.VISIBLE;
                    detailsView.setVisibility(visible ? View.GONE : View.VISIBLE);
                });
            } else {
                if (toggleView != null) toggleView.setVisibility(View.GONE);
                if (detailsView != null) detailsView.setVisibility(View.GONE);
            }
            panel.setVisibility(View.VISIBLE);
        } else {
            TextView status = findViewById(R.id.auth_status);
            if (status != null) {
                status.setText(message);
                status.setTextColor(getColor(success ? R.color.ocean_ink_100 : R.color.ocean_ink_75));
                status.setVisibility(View.VISIBLE);
            }
        }
    }
    private boolean devBypassAvailable() { return BuildConfig.DEBUG && BuildConfig.OCEAN_DEV_AUTH_BYPASS; }
    private void startDevelopmentSession() { if (!devBypassAvailable()) return; developmentSession=true; authState=AuthState.DEV_BYPASS_LOGGED_IN; showLoading(this::showMain); }

    private void showMain() {
        setContentView(R.layout.activity_main);
        EditText eyePrompt = findViewById(R.id.prompt);
        studio.ocean.app.render.RoboticEyeView roboticEye = findViewById(R.id.robotic_eye);
        roboticEyeView = roboticEye;
        if (eyePrompt != null && roboticEye != null) {
            eyePrompt.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                    roboticEye.setTyping(eyePrompt.hasFocus() && text.length() > 0);
                }
                @Override public void afterTextChanged(Editable text) {}
            });
            eyePrompt.setOnFocusChangeListener((view, focused) -> roboticEye.setTyping(focused && eyePrompt.length() > 0));
            View mainRoot = findViewById(R.id.main_root);
            if (mainRoot != null) {
                mainRoot.setOnTouchListener((v, event) -> {
                    if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                        float nx = event.getX() / Math.max(1f, v.getWidth());
                        float ny = event.getY() / Math.max(1f, v.getHeight());
                        roboticEye.setGaze(nx, ny);
                    }
                    return false;
                });
            }
        }
        if (eyePrompt != null) eyePrompt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                showSlashOptions(text.toString());
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        sidebar=findViewById(R.id.sidebar);
        agentControlsDrawer=findViewById(R.id.agent_controls_drawer);
        backdrop=findViewById(R.id.drawer_backdrop);
        agentControlsPanel = new AgentControlsPanel(this, agentControlsDrawer, new AgentControlsPanel.Host() {
            @Override public void close() { closeAgentControls(); }
            @Override public void openPlugins() { startActivity(new Intent(MainActivity.this, PluginCenterActivity.class)); }
            @Override public void openByok() { closeAgentControls(); showByokPage(); }
            @Override public void openDevice() { startActivity(new Intent(MainActivity.this, studio.ocean.app.device.DeviceAccessActivity.class)); }
            @Override public void openRuntime() { startActivity(new Intent(MainActivity.this, studio.ocean.app.runtime.RuntimePortsActivity.class)); }
            @Override public OceanByokManager byok() { return byokManager; }
            @Override public boolean agentRunning() { return agentRunner != null && agentRunner.isRunning(); }
        });
        safeClick(R.id.menu_button, v -> openDrawer());
        safeClick(R.id.agent_controls_button, v -> openAgentControls());
        if (backdrop != null) backdrop.setOnClickListener(v -> { if (agentControlsOpen) closeAgentControls(); else closeDrawer(); });
        safeClick(R.id.sidebar_new_chat, v -> newChat());

        TextView modelBtn = findViewById(R.id.model_button);
        if (modelBtn != null) modelBtn.setOnClickListener(v -> showModelHubChooser());
        View headerBlock = findViewById(R.id.header_title_block);
        if (headerBlock != null) headerBlock.setOnClickListener(v -> showModelHubChooser());
        safeClick(R.id.history_button, v -> refreshAgentSession());
        safeClick(R.id.new_chat_button, v -> newChat());
        safeClick(R.id.add_button, v -> showComposerActionsSheet());
        safeClick(R.id.mic_button, v -> startVoiceInput());
        updateTopModelChip();
        safeClick(R.id.send_button, v -> { if (agentRunner != null && agentRunner.isRunning()) agentRunner.cancel(); else submitAgentPrompt(); });

        bindGroup(R.id.group_workspace,R.id.workspace_children,R.id.chevron_workspace);
        bindGroup(R.id.group_agents,R.id.agents_children,R.id.chevron_agents);
        bindGroup(R.id.group_tools,R.id.tools_children,R.id.chevron_tools);
        bindGroup(R.id.group_connections,R.id.connections_children,R.id.chevron_connections);
        View connChevron = findViewById(R.id.chevron_connections);
        if (connChevron != null) connChevron.setRotation(90f);
        bindDestination(R.id.nav_agent,"OceanStudio");
        bindDestination(R.id.nav_editor,"Editor");
        bindDestination(R.id.nav_files,"Files");
        bindDestination(R.id.nav_preview,"Preview");
        safeClick(R.id.nav_terminal, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.terminal.OceanTerminalActivity.class)); });
        safeClick(R.id.nav_x11, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.render.OceanX11Activity.class)); });
        safeClick(R.id.nav_playground, v -> { closeDrawer(); startActivity(new Intent(this, PlaygroundActivity.class)); });
        safeClick(R.id.nav_library, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.library.OceanLibraryActivity.class)); });
        safeClick(R.id.nav_viewport, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.render.OceanViewportActivity.class)); });
        safeClick(R.id.nav_runtime_ports, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.runtime.RuntimePortsActivity.class)); });
        safeClick(R.id.nav_browser, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.browser.BrowserActivity.class)); });
        safeClick(R.id.nav_private_browser, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.browser.secure.SecureBrowserActivity.class)); });
        safeClick(R.id.nav_agent_settings, v -> { closeDrawer(); openAgentControls(); });
        safeClick(R.id.nav_hub_device, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.device.DeviceAccessActivity.class)); });
        safeClick(R.id.nav_crash_diagnostics, v -> { closeDrawer(); startActivity(new Intent(this, CrashDiagnosticsActivity.class)); });
        safeClick(R.id.nav_models, v -> { closeDrawer(); showModelHubChooser(); });
        safeClick(R.id.nav_providers, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.providers.ProvidersConnectActivity.class)); });
        safeClick(R.id.nav_local_models, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.models.local.LocalModelsActivity.class)); });
        safeClick(R.id.nav_plugins, v -> { closeDrawer(); startActivity(new Intent(this, PluginCenterActivity.class)); });
        safeClick(R.id.nav_mcp_host, v -> { closeDrawer(); startActivity(new Intent(this, studio.ocean.app.mcp.OceanMcpHostActivity.class)); });

        LinearLayout toolsChildren = findViewById(R.id.tools_children);
        if (toolsChildren != null) {
            TextView byokNav = new TextView(this);
            byokNav.setText("BYOK Custom Endpoint");
            byokNav.setTextColor(getColor(R.color.ocean_ink));
            byokNav.setTextSize(14f);
            byokNav.setGravity(Gravity.CENTER_VERTICAL);
            byokNav.setMinimumHeight(dp(48));
            byokNav.setPadding(dp(48), 0, dp(20), 0);
            byokNav.setCompoundDrawablesWithIntrinsicBounds(getDrawable(R.drawable.ic_tools), null, null, null);
            byokNav.setCompoundDrawablePadding(dp(14));
            byokNav.setOnClickListener(v -> { closeDrawer(); showByokPage(); });
            toolsChildren.addView(byokNav, 1);
        }

        findViewById(R.id.sign_out).setOnClickListener(v -> { developmentSession=false; authState=authClient.configured()?AuthState.CONFIGURED_LOGGED_OUT:AuthState.CONFIGURATION_MISSING; getSharedPreferences(PREFS,MODE_PRIVATE).edit().clear().apply(); showAuth(); });
        TextView versionView = findViewById(R.id.app_version_provenance);
        if (versionView != null) {
            String commit = BuildConfig.OCEAN_BUILD_COMMIT;
            if (commit != null && commit.length() > 8) commit = commit.substring(0, 8);
            versionView.setText("v" + BuildConfig.VERSION_NAME + " (" + commit + ")");
            versionView.setOnClickListener(v -> {
                closeDrawer();
                startActivity(new Intent(this, CrashDiagnosticsActivity.class));
            });
        }
        sidebar.post(() -> { int width=Math.min((int)(getResources().getDisplayMetrics().widthPixels*.76f),(int)(360*getResources().getDisplayMetrics().density)); ViewGroup.LayoutParams p=sidebar.getLayoutParams(); p.width=width; sidebar.setLayoutParams(p); sidebar.setTranslationX(-width); });
        View skeleton=findViewById(R.id.home_skeleton), content=findViewById(R.id.home_content);
        if (skeleton != null && content != null) {
            content.post(() -> { skeleton.animate().alpha(0f).setDuration(200).withEndAction(() -> skeleton.setVisibility(View.GONE)).start(); content.animate().alpha(1f).translationY(0f).setDuration(240).start(); });
        }
        View recentSkeleton=findViewById(R.id.recent_skeleton);
        if (recentSkeleton != null) {
            recentSkeleton.post(() -> { recentSkeleton.animate().alpha(0f).setDuration(180).withEndAction(() -> { recentSkeleton.setVisibility(View.GONE); refreshRecentSessions(); }).start(); });
        }

        initChatContainer();
    }

    private void initChatContainer() {
        View homeContent = findViewById(R.id.home_content);
        if (homeContent != null && homeContent.getParent() instanceof FrameLayout) {
            contentFrame = (FrameLayout) homeContent.getParent();
            chatScrollView = new ScrollView(this);
            chatScrollView.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            chatScrollView.setBackgroundColor(0x00000000);
            chatScrollView.setClipToPadding(false);
            chatScrollView.setVisibility(View.GONE);

            chatMessagesLayout = new LinearLayout(this);
            chatMessagesLayout.setOrientation(LinearLayout.VERTICAL);
            int pad = dp(16);
            chatMessagesLayout.setPadding(pad, dp(12), pad, dp(16));
            chatScrollView.addView(chatMessagesLayout, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            contentFrame.addView(chatScrollView);
        }
    }

    private void setRoboticEyeVisible(boolean visible) {
        if (roboticEyeView == null) roboticEyeView = findViewById(R.id.robotic_eye);
        if (roboticEyeView == null) return;
        if (visible) {
            roboticEyeView.setVisibility(View.VISIBLE);
            roboticEyeView.onResume();
        } else {
            roboticEyeView.onPause();
            roboticEyeView.setVisibility(View.GONE);
        }
    }

    private void startVoiceInput() {
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Ocean");
            if (intent.resolveActivity(getPackageManager()) != null && speechLauncher != null) {
                speechLauncher.launch(intent);
            } else {
                Toast.makeText(this, "Voice input is not available on this device", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Voice input unavailable", Toast.LENGTH_SHORT).show();
        }
    }

    private void showComposerActionsSheet() {
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(8), dp(20), dp(16));
        Dialog[] dialogRef = new Dialog[1];

        LinearLayout optProviders = createHubChooserOption(R.drawable.ic_connections, "AI Providers", "Connect or switch cloud providers");
        optProviders.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivity(new Intent(this, studio.ocean.app.providers.ProvidersConnectActivity.class));
        });
        sheet.addView(optProviders);

        LinearLayout optLocal = createHubChooserOption(R.drawable.ic_models, "Local Models", "Run GGUF models on this device");
        optLocal.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivity(new Intent(this, studio.ocean.app.models.local.LocalModelsActivity.class));
        });
        sheet.addView(optLocal);

        LinearLayout optTerminal = createHubChooserOption(R.drawable.ic_terminal, "Ocean Terminal", "Open shell and packages");
        optTerminal.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivity(new Intent(this, studio.ocean.app.terminal.OceanTerminalActivity.class));
        });
        sheet.addView(optTerminal);

        LinearLayout optBrowser = createHubChooserOption(R.drawable.ic_browser_private_nav, "Private Browser", "Ephemeral web research");
        optBrowser.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivity(new Intent(this, studio.ocean.app.browser.secure.SecureBrowserActivity.class));
        });
        sheet.addView(optBrowser);

        LinearLayout optSearch = createHubChooserOption(R.drawable.ic_search, "Search chats & commands", "Filter recent prompts and /commands");
        optSearch.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            openAgentSearch();
        });
        sheet.addView(optSearch);

        LinearLayout optSlash = createHubChooserOption(R.drawable.ic_tools, "Slash commands", "Insert / to browse commands and skills");
        optSlash.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            setStarterPrompt("/");
        });
        sheet.addView(optSlash);

        dialogRef[0] = OceanModal.create(this)
                .setTitle("Quick Actions")
                .setCustomView(sheet)
                .setNegativeButton("Close", null)
                .show();
    }

    private void closeByokPage() {
        if (contentFrame == null) return;
        View oldByok = contentFrame.findViewWithTag("BYOK_VIEW");
        if (oldByok != null) contentFrame.removeView(oldByok);
        boolean hasMessages = chatMessagesLayout != null && chatMessagesLayout.getChildCount() > 0;
        View home = findViewById(R.id.home_content);
        if (hasMessages) {
            if (home != null) home.setVisibility(View.GONE);
            if (chatScrollView != null) chatScrollView.setVisibility(View.VISIBLE);
            setRoboticEyeVisible(false);
        } else {
            if (chatScrollView != null) chatScrollView.setVisibility(View.GONE);
            if (home != null) home.setVisibility(View.VISIBLE);
            setRoboticEyeVisible(true);
        }
    }

    private void showByokPage() {
        if (contentFrame == null) initChatContainer();
        View home = findViewById(R.id.home_content);
        if (home != null) home.setVisibility(View.GONE);
        if (chatScrollView != null) chatScrollView.setVisibility(View.GONE);
        setRoboticEyeVisible(false);

        View oldByok = contentFrame.findViewWithTag("BYOK_VIEW");
        if (oldByok != null) contentFrame.removeView(oldByok);

        TextView screenTitle = findViewById(R.id.screen_title);
        if (screenTitle != null) screenTitle.setText("Providers");

        ScrollView scroll = new ScrollView(this);
        scroll.setTag("BYOK_VIEW");
        scroll.setBackgroundColor(0xFFFFFFFF);
        scroll.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        layout.setPadding(pad, dp(12), pad, pad);

        TextView backBtn = new TextView(this);
        backBtn.setText("← Back to chat");
        backBtn.setTextSize(13.5f);
        backBtn.setTypeface(null, Typeface.BOLD);
        backBtn.setTextColor(getColor(R.color.ocean_text_secondary));
        backBtn.setPadding(0, dp(4), 0, dp(14));
        backBtn.setOnClickListener(v -> closeByokPage());
        layout.addView(backBtn);

        TextView title = new TextView(this);
        title.setText("Models & connections");
        title.setTextSize(24f);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(0xFF191817);
        layout.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Connect your model to chat and run commands in Ocean. Terminal results appear here, without opening the terminal screen.");
        sub.setTextSize(14f);
        sub.setLineSpacing(dp(3),1f);
        sub.setTextColor(0xFF7B7873);
        sub.setPadding(0, dp(10), 0, dp(22));
        layout.addView(sub);
        addDivider(layout, 8);

        TextView pLabel = new TextView(this);
        pLabel.setText("SERVICE PROVIDER");
        pLabel.setTextSize(12f);
        pLabel.setTypeface(null, Typeface.BOLD);
        pLabel.setTextColor(0xFF191817);
        layout.addView(pLabel);

        Spinner providerSpinner = new Spinner(this);
        String[] providers = {"Google AI (Gemini)", "Anthropic (Claude)", "OpenAI", "Custom Endpoint"};
        ArrayAdapter<String> pAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, providers);
        providerSpinner.setAdapter(pAdapter);
        providerSpinner.setBackgroundResource(R.drawable.composer_background);
        layout.addView(providerSpinner,new LinearLayout.LayoutParams(-1,dp(52)));

        TextView mLabel = new TextView(this);
        mLabel.setText("ACTIVE MODEL");
        mLabel.setTextSize(12f);
        mLabel.setTypeface(null, Typeface.BOLD);
        mLabel.setTextColor(0xFF191817);
        mLabel.setPadding(0, dp(20), 0, dp(8));
        layout.addView(mLabel);

        EditText modelInput = new EditText(this);
        modelInput.setHint("Model ID, e.g. gemini-2.5-flash");
        modelInput.setSingleLine(true);
        modelInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        modelInput.setText(byokManager.getModel());
        modelInput.setBackgroundResource(R.drawable.composer_background);
        modelInput.setPadding(dp(14),0,dp(14),0);
        modelInput.setTextSize(15f);
        layout.addView(modelInput,new LinearLayout.LayoutParams(-1,dp(52)));
        TextView modelHelp = new TextView(this);
        modelHelp.setText("Use the exact model ID from your provider. The provider name (for example, google) is not a model ID.");
        modelHelp.setTextSize(12f); modelHelp.setTextColor(0xFF73777D); modelHelp.setPadding(0, dp(8), 0, dp(16));
        layout.addView(modelHelp);
        addDivider(layout, 4);

        String curProv = byokManager.getProvider();
        if (OceanByokManager.PROVIDER_ANTHROPIC.equals(curProv)) providerSpinner.setSelection(1);
        else if (OceanByokManager.PROVIDER_OPENAI.equals(curProv)) providerSpinner.setSelection(2);
        else if (OceanByokManager.PROVIDER_CUSTOM.equals(curProv)) providerSpinner.setSelection(3);
        else providerSpinner.setSelection(0);

        TextView kLabel = new TextView(this);
        kLabel.setText("API KEY");
        kLabel.setTextSize(12f);
        kLabel.setTypeface(null, Typeface.BOLD);
        kLabel.setTextColor(0xFF191817);
        kLabel.setPadding(0, dp(20), 0, dp(8));
        layout.addView(kLabel);

        EditText keyInput = new EditText(this);
        keyInput.setHint("AIzaSy... / sk-ant-... / sk-...");
        keyInput.setText(byokManager.getApiKey());
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setBackgroundResource(R.drawable.composer_background);
        keyInput.setPadding(dp(14),0,dp(14),0);
        keyInput.setTextSize(15f);
        keyInput.setSingleLine(true);
        layout.addView(keyInput,new LinearLayout.LayoutParams(-1,dp(52)));

        TextView bLabel = new TextView(this);
        bLabel.setText("API BASE URL");
        bLabel.setTextSize(12f);
        bLabel.setTypeface(null, Typeface.BOLD);
        bLabel.setTextColor(0xFF191817);
        bLabel.setPadding(0, dp(20), 0, dp(8));
        layout.addView(bLabel);

        EditText urlInput = new EditText(this);
        urlInput.setText(byokManager.getBaseUrl());
        urlInput.setBackgroundResource(R.drawable.composer_background);
        urlInput.setPadding(dp(14),0,dp(14),0);
        urlInput.setTextSize(15f);
        urlInput.setSingleLine(true);
        layout.addView(urlInput,new LinearLayout.LayoutParams(-1,dp(52)));
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            @Override public void onItemSelected(AdapterView<?> parent,View view,int position,long id){
                modelInput.setHint(position == 0 ? "gemini-2.5-flash" : position == 1 ? "claude model ID" : "Provider model ID");
                String old=urlInput.getText().toString();
                if(old.isEmpty()||old.contains("generativelanguage.googleapis.com")||old.contains("api.anthropic.com")||old.contains("api.openai.com")){
                    if(position==0)urlInput.setText("https://generativelanguage.googleapis.com");
                    else if(position==1)urlInput.setText("https://api.anthropic.com/v1");
                    else if(position==2)urlInput.setText("https://api.openai.com/v1");
                    else urlInput.setText("");
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent){}
        });

        TextView connectionStatus = new TextView(this);
        connectionStatus.setText(byokManager.isVerified()?"Connected · last configuration verified":"Not connected");
        connectionStatus.setTextColor(byokManager.isVerified()?0xFF18794E:0xFF7B7873);
        connectionStatus.setTextSize(13f);
        connectionStatus.setPadding(0,dp(20),0,0);
        layout.addView(connectionStatus);

        Button saveBtn = new Button(this);
        saveBtn.setText("Save & Test Connection");
        saveBtn.setAllCaps(false);
        saveBtn.setTextColor(0xFFFFFFFF);
        saveBtn.setBackgroundColor(0xFF191817);
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int)(48 * getResources().getDisplayMetrics().density));
        btnParams.topMargin = (int)(28 * getResources().getDisplayMetrics().density);
        layout.addView(saveBtn, btnParams);

        saveBtn.setOnClickListener(v -> {
            int pPos = providerSpinner.getSelectedItemPosition();
            String prov = pPos == 0 ? OceanByokManager.PROVIDER_GOOGLE :
                          pPos == 1 ? OceanByokManager.PROVIDER_ANTHROPIC :
                          pPos == 2 ? OceanByokManager.PROVIDER_OPENAI : OceanByokManager.PROVIDER_CUSTOM;
            String mod = modelInput.getText().toString().trim();
            String key = keyInput.getText().toString().trim();
            String burl = urlInput.getText().toString().trim();
            if (mod.isEmpty()) {
                connectionStatus.setText(getString(R.string.provider_model_required));
                connectionStatus.setTextColor(0xFFB3261E);
                return;
            }
            if (key.isEmpty()) {
                connectionStatus.setText(getString(R.string.provider_key_required));
                connectionStatus.setTextColor(0xFFB3261E);
                return;
            }

            try { byokManager.saveConfig(prov,mod,key,burl); }
            catch(Exception error){ connectionStatus.setText(error.getMessage());connectionStatus.setTextColor(0xFFB3261E);return; }
            saveBtn.setEnabled(false); providerSpinner.setEnabled(false); modelInput.setEnabled(false); keyInput.setEnabled(false); urlInput.setEnabled(false);
            connectionStatus.setText("Testing connection…");
            agentRunner.testConnection(new OceanAgentRunner.ConnectionCallback(){
                @Override public void onSuccess(){runOnUiThread(()->{saveBtn.setEnabled(true);providerSpinner.setEnabled(true);modelInput.setEnabled(true);keyInput.setEnabled(true);urlInput.setEnabled(true);modelInput.setText(byokManager.getModel());connectionStatus.setText("Connected · authenticated request succeeded");connectionStatus.setTextColor(0xFF18794E);TextView mb=findViewById(R.id.model_button);if(mb!=null)mb.setText(byokManager.getModel());updateTopModelChip();});}
                @Override public void onFailure(String error){runOnUiThread(()->{saveBtn.setEnabled(true);providerSpinner.setEnabled(true);modelInput.setEnabled(true);keyInput.setEnabled(true);urlInput.setEnabled(true);connectionStatus.setText("Not connected · "+error);connectionStatus.setTextColor(0xFFB3261E);});}
            });
        });

        scroll.addView(layout);
        contentFrame.addView(scroll);
    }

    private void setStarterPrompt(String text) {
        EditText prompt=findViewById(R.id.prompt);
        if(prompt==null)return;
        prompt.setText(text);
        prompt.setSelection(prompt.length());
        prompt.requestFocus();
    }

    private void showSlashOptions(String input) {
        LinearLayout menu = findViewById(R.id.slash_menu);
        LinearLayout options = findViewById(R.id.slash_options);
        View slashScroll = findViewById(R.id.slash_scroll);
        if (menu == null || options == null) return;
        String query = input == null ? "" : input.trim().toLowerCase(java.util.Locale.ROOT);
        if (!query.startsWith("/") || query.contains(" ")) {
            menu.setVisibility(View.GONE);
            return;
        }
        boolean wasHidden = menu.getVisibility() != View.VISIBLE;
        options.removeAllViews();
        java.util.ArrayList<String[]> commands = new java.util.ArrayList<>();
        java.util.HashSet<String> skillCommands = new java.util.HashSet<>();
        for (String[] command : SLASH_COMMANDS) commands.add(command);
        try {
            JSONArray skills = new OceanAgentHubStore(this).skills();
            for (int i = 0; i < skills.length(); i++) {
                JSONObject s = skills.optJSONObject(i);
                if (s == null) continue;
                String id = s.optString("id");
                if (id.isEmpty()) continue;
                String slash = "/" + id.toLowerCase(java.util.Locale.ROOT);
                skillCommands.add(slash);
                commands.add(new String[]{"/" + id, s.optString("description", s.optString("title"))});
            }
        } catch (Exception ignored) {}
        String lastSection = "";
        int matchCount = 0;
        for (String[] command : commands) {
            String cmdLower = command[0].toLowerCase(java.util.Locale.ROOT);
            if (!cmdLower.startsWith(query)) continue;
            matchCount++;
            boolean skillEntry = skillCommands.contains(cmdLower);
            String section = cmdLower.equals("/run") || cmdLower.equals("/terminal") ? "Actions"
                    : skillEntry ? "Skills" : "Commands";
            if (!section.equals(lastSection)) {
                lastSection = section;
                TextView header = new TextView(this);
                header.setText(section);
                header.setTextSize(11f);
                header.setTypeface(null, Typeface.BOLD);
                header.setTextColor(0xFF8A8A8A);
                header.setPadding(dp(16), dp(10), dp(12), dp(4));
                options.addView(header);
            }
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setMinimumHeight(dp(46));
            item.setPadding(dp(16), dp(8), dp(12), dp(8));
            item.setBackgroundResource(R.drawable.nav_item_background);
            TextView title = new TextView(this);
            title.setText(command[0]);
            title.setTextSize(14f);
            title.setTypeface(null, Typeface.BOLD);
            title.setTextColor(0xFF111111);
            TextView desc = new TextView(this);
            desc.setText(command[1]);
            desc.setTextSize(12f);
            desc.setTextColor(0xFF666666);
            item.addView(title);
            item.addView(desc);
            item.setOnClickListener(view -> {
                menu.setVisibility(View.GONE);
                executeSlashCommand(command[0]);
                if (!cmdLower.equals("/run")) {
                    EditText prompt = findViewById(R.id.prompt);
                    if (prompt != null && prompt.getText().toString().trim().startsWith("/")) prompt.setText("");
                }
            });
            options.addView(item);
        }
        if (matchCount == 0) {
            menu.setVisibility(View.GONE);
            return;
        }
        if (slashScroll != null) {
            ViewGroup.LayoutParams lp = slashScroll.getLayoutParams();
            lp.height = matchCount > 3 ? dp(196) : ViewGroup.LayoutParams.WRAP_CONTENT;
            slashScroll.setLayoutParams(lp);
        }
        menu.setVisibility(View.VISIBLE);
        if (wasHidden) {
            menu.setAlpha(0f);
            menu.setTranslationY(dp(6));
            menu.animate().alpha(1f).translationY(0f).setDuration(140).start();
        }
    }

    private boolean executeSlashCommand(String input) {
        String[] split = input.trim().split("\\s+", 2);
        String command = split[0].toLowerCase(java.util.Locale.ROOT);
        switch (command) {
            case "/run":
                if (split.length == 1 || split[1].trim().isEmpty()) {
                    setStarterPrompt("$ ");
                } else {
                    setStarterPrompt("$ " + split[1].trim());
                    submitAgentPrompt();
                }
                return true;
            case "/terminal":
                startActivity(new Intent(this, studio.ocean.app.terminal.OceanTerminalActivity.class));
                return true;
            case "/new": newChat(); return true;
            case "/providers":
                startActivity(new Intent(this, studio.ocean.app.providers.ProvidersConnectActivity.class));
                return true;
            case "/local":
                startActivity(new Intent(this, studio.ocean.app.models.local.LocalModelsActivity.class));
                return true;
            case "/browser":
                startActivity(new Intent(this, studio.ocean.app.browser.secure.SecureBrowserActivity.class));
                return true;
            case "/model": showModelHubChooser(); return true;
            case "/settings": openAgentControls("model"); return true;
            case "/skills": openAgentControls("skills"); return true;
            case "/mcp": startActivity(new Intent(this, PluginCenterActivity.class).putExtra("hub_section", "mcps")); return true;
            case "/mcp-server": startActivity(new Intent(this, studio.ocean.app.mcp.OceanMcpHostActivity.class)); return true;
            case "/library": startActivity(new Intent(this, studio.ocean.app.library.OceanLibraryActivity.class)); return true;
            case "/viewport": startActivity(new Intent(this, studio.ocean.app.render.OceanViewportActivity.class)); return true;
            case "/storage": startActivity(new Intent(this, studio.ocean.app.device.DeviceAccessActivity.class)); return true;
            case "/function": openAgentControls("functions"); return true;
            case "/forge": startActivity(new Intent(this, OceanForgeActivity.class)); return true;
            case "/agents": startActivity(new Intent(this, studio.ocean.app.agents.AgentControlCenterActivity.class)); return true;
            case "/rostudio": studio.ocean.app.rostudio.RoStudioBridge.launch(this, null); return true;
            case "/plugins": startActivity(new Intent(this, PluginCenterActivity.class)); return true;
            case "/screen": setStarterPrompt("Inspect my current screen and "); return true;
            case "/files": setStarterPrompt("Work with my files to "); return true;
            case "/mode":
                LinearLayout modeList = new LinearLayout(this);
                modeList.setOrientation(LinearLayout.VERTICAL);
                String[] modes = {"Cost efficient · shorter runs", "Work efficient · full capacity"};
                String[] modeKeys = {"cost", "work"};
                Dialog[] modeDialog = new Dialog[1];
                for (int mi = 0; mi < modes.length; mi++) {
                    final String k = modeKeys[mi];
                    TextView mItem = new TextView(this);
                    mItem.setText(modes[mi]);
                    mItem.setTextSize(13f);
                    mItem.setTextColor(getColor(R.color.ocean_ink));
                    mItem.setBackgroundResource(R.drawable.settings_row_background);
                    mItem.setPadding(dp(12), dp(12), dp(12), dp(12));
                    LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    mlp.bottomMargin = dp(6);
                    mItem.setLayoutParams(mlp);
                    mItem.setOnClickListener(v -> {
                        if (modeDialog[0] != null) modeDialog[0].dismiss();
                        changeAgentMode(k);
                    });
                    modeList.addView(mItem);
                }
                modeDialog[0] = OceanModal.create(this)
                        .setTitle("Agent Mode")
                        .setExplanation("Select agent resource optimization strategy.")
                        .setCustomView(modeList)
                        .setNegativeButton("Cancel", null)
                        .show();
                return true;
            case "/cost": changeAgentMode("cost"); return true;
            case "/work": changeAgentMode("work"); return true;
            default:
                JSONObject skill = new OceanAgentHubStore(this).findSkillBySlash(command);
                if (skill != null) {
                    new OceanAgentHubStore(this).setSkillConnected(skill.optString("id"), true);
                    setStarterPrompt("Apply the " + skill.optString("title") + " skill to ");
                    openAgentControls("skills");
                    return true;
                }
                return false;
        }
    }

    private void changeAgentMode(String mode) {
        new OceanAgentSettings(this).setAgentMode(mode);
        Toast.makeText(this, "Agent mode: " + ("cost".equals(mode) ? "Cost efficient" : "Work efficient"),
                Toast.LENGTH_SHORT).show();
    }

    private void bindQuickDestination(String title) {
        Toast.makeText(this, title + " · choose what Ocean should use", Toast.LENGTH_SHORT).show();
        setStarterPrompt("Use my " + title.toLowerCase(java.util.Locale.ROOT) + " to ");
    }

    private void scrollChatToBottom() {
        if (chatScrollView == null) return;
        chatScrollView.post(() -> chatScrollView.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private void scrollChatIfNearBottom() {
        if (chatScrollView == null || chatScrollView.getChildCount() == 0) return;
        View child = chatScrollView.getChildAt(0);
        int bottomGap = child.getBottom() - (chatScrollView.getHeight() + chatScrollView.getScrollY());
        if (bottomGap <= dp(120)) {
            chatScrollView.post(() -> chatScrollView.fullScroll(ScrollView.FOCUS_DOWN));
        }
    }

    private void submitAgentPrompt() {
        EditText promptInput = findViewById(R.id.prompt);
        if (promptInput == null || agentRunner == null) return;
        String prompt = promptInput.getText().toString().trim();
        if (prompt.isEmpty()) return;
        View slashMenu = findViewById(R.id.slash_menu);
        if (slashMenu != null) slashMenu.setVisibility(View.GONE);
        if (prompt.startsWith("/") && executeSlashCommand(prompt)) {
            promptInput.setText("");
            return;
        }
        if (contentFrame == null || chatMessagesLayout == null || chatScrollView == null) initChatContainer();
        if (chatMessagesLayout == null || chatScrollView == null) return;
        CrashSurvival.begin();
        recordRecentChat(prompt);
        promptInput.setText("");

        View home = findViewById(R.id.home_content);
        if (home != null) home.setVisibility(View.GONE);
        setRoboticEyeVisible(false);
        View byok = contentFrame != null ? contentFrame.findViewWithTag("BYOK_VIEW") : null;
        if (byok != null) contentFrame.removeView(byok);
        chatScrollView.setVisibility(View.VISIBLE);

        addUserMessageCard(prompt);
        recordSharedMainEntry("user", "", prompt);

        LinearLayout agentCard = createAgentResponseCard();
        chatMessagesLayout.addView(agentCard);

        OceanShimmerTextView thoughtView = agentCard.findViewWithTag("THOUGHT_VIEW");
        LinearLayout toolBox = agentCard.findViewWithTag("TOOL_BOX");
        OceanToolCard[] currentTool = {null};
        TextView responseView = agentCard.findViewWithTag("RESPONSE_VIEW");

        scrollChatToBottom();

        CrashSurvival.mark("CHAT_UI_READY");
        setAgentBusy(true);
        agentRunner.processPrompt(prompt, new OceanAgentRunner.AgentCallback() {
            @Override public void onThought(String thought) {
                CrashSurvival.mark("RENDER_AGENT_STATUS");
                thoughtView.setVisibility(View.VISIBLE);
                thoughtView.setText(thought);
                thoughtView.setShimmering(true);
                scrollChatIfNearBottom();
            }

            @Override public void onToolStart(String toolName, String command) {
                CrashSurvival.mark("RENDER_TOOL_CARD");
                thoughtView.setText("Running " + toolName.toLowerCase(java.util.Locale.ROOT) + "…");
                thoughtView.setShimmering(true);
                toolBox.setVisibility(View.VISIBLE);
                currentTool[0] = new OceanToolCard(MainActivity.this, toolName, command);
                toolBox.addView(currentTool[0]);
                recordSharedMainEntry("tool", toolName, "▶ " + toolName + ": " + command);
                scrollChatIfNearBottom();
            }
            @Override public void onToolOutput(String chunk) {
                if (currentTool[0] != null) currentTool[0].append(chunk);
            }
            @Override public void onToolComplete(int exitCode) {
                if (currentTool[0] != null) currentTool[0].complete(exitCode);
                scrollChatIfNearBottom();
            }

            @Override public void onResponse(String response) {
                CrashSurvival.mark("RENDER_AGENT_RESPONSE");
                responseView.setVisibility(View.VISIBLE);
                responseView.setTextColor(getColor(R.color.ocean_text_primary));
                String safeResponse = response == null ? "Agent completed without a text response." : response;
                try {
                    responseView.setText(OceanMessageText.render(safeResponse));
                } catch (Throwable t) {
                    responseView.setText(safeResponse);
                }
                recordSharedMainEntry("assistant", "", safeResponse);
                thoughtView.setVisibility(View.GONE);
                thoughtView.setShimmering(false);
                setAgentBusy(false);
                CrashSurvival.finished();
                scrollChatToBottom();
            }

            @Override public void onError(String error) {
                CrashSurvival.mark("RENDER_AGENT_ERROR");
                responseView.setVisibility(View.VISIBLE);
                String errText = error == null || error.isEmpty() ? "Request failed." : error;
                responseView.setText(errText);
                recordSharedMainEntry("error", "", errText);
                thoughtView.setVisibility(View.GONE);
                thoughtView.setShimmering(false);
                setAgentBusy(false);
                CrashSurvival.finished();
                responseView.setTextColor(0xFFB3261E);
                scrollChatToBottom();
            }
        });
    }

    private void addUserMessageCard(String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.END);
        int padV = dp(10);
        row.setPadding(0, padV, 0, padV);

        TextView bubble = new TextView(this);
        bubble.setText(text);
        bubble.setTextColor(getColor(R.color.ocean_user_bubble_text));
        bubble.setTextSize(15f);
        bubble.setTextIsSelectable(true);
        bubble.setLineSpacing(dp(2), 1f);
        bubble.setBackgroundResource(R.drawable.chat_bubble_user);
        int bubblePadH = dp(14);
        int bubblePadV = dp(10);
        bubble.setPadding(bubblePadH, bubblePadV, bubblePadH, bubblePadV);
        LinearLayout.LayoutParams bubbleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bubbleLp.setMarginStart(dp(48));
        row.addView(bubble, bubbleLp);

        chatMessagesLayout.addView(row);
    }

    private LinearLayout createAgentResponseCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(getColor(R.color.ocean_background));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(12);
        card.setLayoutParams(cardLp);
        int pad = dp(8);
        card.setPadding(dp(2), pad, dp(2), pad);

        TextView head = new TextView(this);
        head.setText("Ocean");
        head.setTextSize(13f);
        head.setTypeface(null, Typeface.BOLD);
        head.setTextColor(getColor(R.color.ocean_text_secondary));
        head.setGravity(Gravity.CENTER_VERTICAL);
        android.graphics.drawable.Drawable icon = getDrawable(R.drawable.ic_agent);
        if (icon != null) {
            icon = icon.mutate();
            icon.setBounds(0, 0, dp(16), dp(16));
            head.setCompoundDrawables(icon, null, null, null);
        }
        head.setCompoundDrawablePadding(dp(8));
        card.addView(head);

        OceanShimmerTextView thought = new OceanShimmerTextView(this);
        thought.setTag("THOUGHT_VIEW");
        thought.setTextColor(getColor(R.color.ocean_text_secondary));
        thought.setTextSize(13.5f);
        thought.setPadding(0, dp(8), 0, dp(6));
        thought.setVisibility(View.GONE);
        card.addView(thought);

        LinearLayout toolBox = new LinearLayout(this);
        toolBox.setTag("TOOL_BOX");
        toolBox.setOrientation(LinearLayout.VERTICAL);
        toolBox.setPadding(0, dp(6), 0, dp(6));
        toolBox.setVisibility(View.GONE);
        card.addView(toolBox);

        TextView response = new TextView(this);
        response.setTag("RESPONSE_VIEW");
        response.setTextColor(getColor(R.color.ocean_text_primary));
        response.setTextSize(15f);
        response.setTextIsSelectable(true);
        response.setLineSpacing(dp(3), 1.05f);
        response.setPadding(0, dp(8), 0, 0);
        response.setVisibility(View.GONE);
        card.addView(response);

        return card;
    }

    private void bindGroup(int parentId,int childId,int chevronId) {
        View parent = findViewById(parentId);
        if (parent != null) parent.setOnClickListener(v -> animateAccordion(findViewById(childId),findViewById(chevronId)));
    }
    private void animateAccordion(View children,View chevron) {
        if (children == null || chevron == null) return;
        boolean expand=children.getVisibility()!=View.VISIBLE; int start=expand?0:children.getHeight();
        if(expand){children.setVisibility(View.VISIBLE); children.measure(View.MeasureSpec.makeMeasureSpec(((View)children.getParent()).getWidth(),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));}
        int end=expand?children.getMeasuredHeight():0; children.setAlpha(expand?0f:1f); ValueAnimator height=ValueAnimator.ofInt(start,end); height.setDuration(220); height.setInterpolator(new DecelerateInterpolator()); height.addUpdateListener(a -> {ViewGroup.LayoutParams p=children.getLayoutParams();p.height=(int)a.getAnimatedValue();children.setLayoutParams(p);children.setAlpha(expand?a.getAnimatedFraction():1f-a.getAnimatedFraction());}); height.addListener(new AnimatorListenerAdapter(){@Override public void onAnimationEnd(Animator a){if(!expand)children.setVisibility(View.GONE);ViewGroup.LayoutParams p=children.getLayoutParams();p.height=expand?ViewGroup.LayoutParams.WRAP_CONTENT:0;children.setLayoutParams(p);}}); height.start(); chevron.animate().rotation(expand?90f:0f).setDuration(200).start();
    }
    private void bindDestination(int id,String title) {
        View v = findViewById(id);
        if (v == null) return;
        v.setOnClickListener(click -> {
            closeDrawer();
            View content = findViewById(R.id.home_content);
            if (content == null) return;
            if (chatScrollView != null) chatScrollView.setVisibility(View.GONE);
            if (contentFrame != null) { View byok = contentFrame.findViewWithTag("BYOK_VIEW"); if (byok != null) contentFrame.removeView(byok); }
            content.setVisibility(View.VISIBLE);
            setRoboticEyeVisible(title.equals("OceanStudio"));
            content.animate().alpha(0f).translationY(6f).setDuration(120).withEndAction(() -> {
                TextView heading=findViewById(R.id.empty_title), message=findViewById(R.id.empty_message);
                TextView st=findViewById(R.id.screen_title); if (st != null) st.setText(title);
                if (heading != null && message != null) {
                    if(title.equals("OceanStudio")){ heading.setText(R.string.build_question); message.setText(R.string.build_subtitle); }
                    else { heading.setText(title); message.setText(getString(R.string.destination_unavailable,title)); }
                }
                content.setTranslationY(6f); content.animate().alpha(1f).translationY(0f).setDuration(190).start();
            }).start();
        });
    }
    private void newChat() {
        if (agentRunner != null && agentRunner.isRunning()) { Toast.makeText(this, "Stop the current request before starting a new chat", Toast.LENGTH_SHORT).show(); return; }
        if (drawerOpen) closeDrawer();
        View slashMenu = findViewById(R.id.slash_menu);
        if (slashMenu != null) slashMenu.setVisibility(View.GONE);
        if (agentRunner != null) agentRunner.resetConversation();
        OceanSharedChatStore.getInstance(this).clear();
        lastSharedChatSig = "";
        if (chatMessagesLayout != null) chatMessagesLayout.removeAllViews();
        if (chatScrollView != null) {
            chatScrollView.scrollTo(0, 0);
            chatScrollView.setVisibility(View.GONE);
        }
        if (contentFrame != null) { View byok = contentFrame.findViewWithTag("BYOK_VIEW"); if (byok != null) contentFrame.removeView(byok); }
        View home = findViewById(R.id.home_content);
        if (home != null) {
            home.setAlpha(1f);
            home.setVisibility(View.VISIBLE);
        }
        setRoboticEyeVisible(true);
        EditText prompt = findViewById(R.id.prompt);
        if (prompt != null) prompt.setText("");
        TextView st = findViewById(R.id.screen_title);
        if (st != null) st.setText(R.string.app_name);
        TextView emptyTitle = findViewById(R.id.empty_title);
        if (emptyTitle != null) emptyTitle.setText(R.string.build_question);
        TextView emptyMsg = findViewById(R.id.empty_message);
        if (emptyMsg != null) emptyMsg.setText(R.string.build_subtitle);
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void selectModelPreset(String presetKey, String label) {
        selectedModelPreset = presetKey;
        updateTopModelChip();
        if (!"auto".equals(presetKey)) {
            Toast.makeText(this, label + " preset · configure API in Models", Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout createHubChooserOption(int iconRes, String titleText, String subtitleText) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        row.setBackgroundResource(R.drawable.settings_row_background);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.ocean_ink_100)));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        iconLp.rightMargin = dp(14);
        row.addView(icon, iconLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        textCol.setLayoutParams(textLp);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(getColor(R.color.ocean_text_primary));
        title.setTextSize(14f);
        title.setTypeface(null, Typeface.BOLD);
        textCol.addView(title);

        TextView sub = new TextView(this);
        sub.setText(subtitleText);
        sub.setTextColor(getColor(R.color.ocean_text_secondary));
        sub.setTextSize(12f);
        sub.setPadding(0, dp(2), 0, 0);
        textCol.addView(sub);

        row.addView(textCol);

        ImageView chevron = new ImageView(this);
        chevron.setImageResource(R.drawable.ic_chevron);
        chevron.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.ocean_text_tertiary)));
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        row.addView(chevron, chevLp);

        return row;
    }

    private void showModelHubChooser() {
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(4), dp(20), dp(16));

        Dialog[] dialogRef = new Dialog[1];

        LinearLayout optProviders = createHubChooserOption(
                R.drawable.ic_connections,
                "AI Providers & Direct Connect",
                "17+ providers: OpenAI, Claude, Gemini, Antigravity, Kimi, DeepSeek, CLI bridges, OAuth"
        );
        optProviders.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivity(new Intent(this, studio.ocean.app.providers.ProvidersConnectActivity.class));
        });
        sheet.addView(optProviders);

        LinearLayout optLocal = createHubChooserOption(
                R.drawable.ic_models,
                "On-Device Local Models (GGUF)",
                "Run SmolLM2, Qwen2.5, Llama 3.2 offline on your device RAM"
        );
        optLocal.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivity(new Intent(this, studio.ocean.app.models.local.LocalModelsActivity.class));
        });
        sheet.addView(optLocal);

        LinearLayout optByok = createHubChooserOption(
                R.drawable.ic_tools,
                "Configure BYOK / Custom Endpoint",
                "Manual API key and custom base URL endpoint configuration"
        );
        optByok.setOnClickListener(v -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            showByokPage();
        });
        sheet.addView(optByok);

        // Live synced connected providers & models
        try {
            java.util.List<studio.ocean.app.providers.model.ProviderConnection> allConns =
                    new studio.ocean.app.providers.state.ProviderConnectionStore(this).listAll();
            android.content.SharedPreferences routePrefs = getSharedPreferences("ocean_agent_route", MODE_PRIVATE);
            String lockedProv = routePrefs.getString("preferred_provider_id", "");
            String lockedModel = routePrefs.getString("preferred_model", "");
            java.util.List<studio.ocean.app.providers.model.ProviderConnection> chatConns = new java.util.ArrayList<>();
            java.util.List<String> toolNames = new java.util.ArrayList<>();
            for (studio.ocean.app.providers.model.ProviderConnection c : allConns) {
                if (c.status != studio.ocean.app.providers.model.ConnectionStatus.CONNECTED) continue;
                if (studio.ocean.app.providers.router.SmartRouter.isChatCapable(c)) {
                    chatConns.add(c);
                } else {
                    toolNames.add(c.providerId);
                }
            }
            if (!chatConns.isEmpty()) {
                TextView connHeader = new TextView(this);
                connHeader.setText("CONNECTED PROVIDERS & MODELS (" + chatConns.size() + ")");
                connHeader.setTextSize(11f);
                connHeader.setTypeface(null, Typeface.BOLD);
                connHeader.setTextColor(getColor(R.color.ocean_text_tertiary));
                connHeader.setPadding(0, dp(12), 0, dp(4));
                sheet.addView(connHeader);
                for (studio.ocean.app.providers.model.ProviderConnection c : chatConns) {
                    String modelId = (c.selectedModel != null && !c.selectedModel.isEmpty()) ? c.selectedModel : "default";
                    boolean isLocked = c.providerId.equalsIgnoreCase(lockedProv) && (lockedModel.isEmpty() || lockedModel.equals(modelId));
                    TextView row = new TextView(this);
                    row.setText(c.providerId + " · " + modelId + (isLocked ? "  ✓" : ""));
                    row.setTextColor(getColor(R.color.ocean_text_primary));
                    row.setTextSize(13.5f);
                    row.setPadding(dp(12), dp(10), dp(12), dp(10));
                    row.setBackgroundResource(R.drawable.settings_row_background);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.bottomMargin = dp(4);
                    row.setLayoutParams(lp);
                    row.setOnClickListener(v -> {
                        routePrefs.edit()
                                .putString("preferred_provider_id", c.providerId)
                                .putString("preferred_model", modelId)
                                .apply();
                        updateTopModelChip();
                        Toast.makeText(this, "Switched to " + c.providerId + " · " + modelId, Toast.LENGTH_SHORT).show();
                        if (dialogRef[0] != null) dialogRef[0].dismiss();
                    });
                    sheet.addView(row);
                    if (c.models != null && c.models.size() > 1) {
                        int shown = 0;
                        for (studio.ocean.app.providers.model.ModelDescriptor md : c.models) {
                            if (md == null || md.id == null || md.id.equals(modelId)) continue;
                            if (++shown > 4) break;
                            boolean mLocked = c.providerId.equalsIgnoreCase(lockedProv) && md.id.equals(lockedModel);
                            TextView mRow = new TextView(this);
                            mRow.setText("   ↳ " + md.id + (mLocked ? "  ✓" : ""));
                            mRow.setTextColor(getColor(R.color.ocean_text_secondary));
                            mRow.setTextSize(12.5f);
                            mRow.setPadding(dp(12), dp(7), dp(12), dp(7));
                            mRow.setOnClickListener(v -> {
                                routePrefs.edit()
                                        .putString("preferred_provider_id", c.providerId)
                                        .putString("preferred_model", md.id)
                                        .apply();
                                updateTopModelChip();
                                Toast.makeText(this, "Switched to " + c.providerId + " · " + md.id, Toast.LENGTH_SHORT).show();
                                if (dialogRef[0] != null) dialogRef[0].dismiss();
                            });
                            sheet.addView(mRow);
                        }
                    }
                }
            }
            if (!toolNames.isEmpty()) {
                int provToolCount = studio.ocean.app.providers.ProviderTemplateRegistry.listConnectedTools(this).size();
                TextView toolsInfo = new TextView(this);
                toolsInfo.setText("Connected tools active: " + String.join(", ", toolNames) + " (" + provToolCount + " tools)");
                toolsInfo.setTextSize(11.5f);
                toolsInfo.setTextColor(0xFF0F766E);
                toolsInfo.setPadding(0, dp(8), 0, dp(2));
                sheet.addView(toolsInfo);
            }
        } catch (Throwable ignored) {}

        TextView presetsHeader = new TextView(this);
        presetsHeader.setText("MODEL PRESETS");
        presetsHeader.setTextSize(11f);
        presetsHeader.setTypeface(null, Typeface.BOLD);
        presetsHeader.setTextColor(getColor(R.color.ocean_text_tertiary));
        presetsHeader.setPadding(0, dp(12), 0, dp(4));
        sheet.addView(presetsHeader);

        String[][] presets = {
                {"auto", "Auto"},
                {"gemini", "Gemini Flash"},
                {"claude", "Claude Sonnet"},
                {"gpt", "GPT-4o"}
        };
        for (String[] preset : presets) {
            boolean on = preset[0].equals(selectedModelPreset);
            TextView row = new TextView(this);
            row.setText(preset[1] + (on ? "  ✓" : ""));
            row.setTextColor(getColor(R.color.ocean_text_primary));
            row.setTextSize(14);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackgroundResource(R.drawable.settings_row_background);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(4);
            row.setLayoutParams(lp);
            row.setOnClickListener(v -> {
                if ("auto".equals(preset[0])) {
                    getSharedPreferences("ocean_agent_route", MODE_PRIVATE).edit()
                            .remove("preferred_provider_id")
                            .remove("preferred_model")
                            .apply();
                }
                selectModelPreset(preset[0], preset[1]);
                if (dialogRef[0] != null) dialogRef[0].dismiss();
            });
            sheet.addView(row);
        }

        dialogRef[0] = OceanModal.create(this)
                .setTitle("AI Models & Providers")
                .setExplanation("Select how you want OceanStudio to run inference.")
                .setCustomView(sheet)
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showHeaderModelPicker() {
        showModelHubChooser();
    }

    private void refreshAgentSession() {
        if (agentRunner != null && agentRunner.isRunning()) {
            Toast.makeText(this, "Stop the current request before refreshing", Toast.LENGTH_SHORT).show();
            return;
        }
        newChat();
        refreshAgentControlsSummary();
        Toast.makeText(this, "Agent session refreshed", Toast.LENGTH_SHORT).show();
    }

    private void updateTopModelChip() {
        TextView sub = findViewById(R.id.top_model_chip);
        TextView modelBtn = findViewById(R.id.model_button);

        // Mirror OceanAgentRunner routing: honor explicit local override first.
        try {
            studio.ocean.app.models.local.LocalModelManager lmm = studio.ocean.app.models.local.LocalModelManager.getInstance(this);
            if (lmm.isLocalOverrideEnabled()) {
                studio.ocean.app.models.local.LocalModel local = lmm.getConnectedModel();
                if (local != null) {
                    if (sub != null) sub.setText("Local · " + local.displayName);
                    if (modelBtn != null) modelBtn.setText(local.displayName);
                    return;
                }
            }
        } catch (Throwable ignored) {}

        // Use SmartRouter over verified CONNECTED chat-capable provider connections only.
        try {
            java.util.List<studio.ocean.app.providers.model.ProviderConnection> conns = new studio.ocean.app.providers.state.ProviderConnectionStore(this).listAll();
            android.content.SharedPreferences routePrefs = getSharedPreferences("ocean_agent_route", MODE_PRIVATE);
            String preferredProvider = routePrefs.getString("preferred_provider_id", "");
            String preferredModel = routePrefs.getString("preferred_model", "");
            studio.ocean.app.providers.router.SmartRouter.RouteDecision decision =
                    new studio.ocean.app.providers.router.SmartRouter().selectRoute(
                            conns, false, false, true,
                            preferredProvider.isEmpty() ? null : preferredProvider, false);
            if (decision != null) {
                studio.ocean.app.providers.model.ProviderConnection active = decision.connection;
                String modelStr = (!preferredProvider.isEmpty() && preferredProvider.equalsIgnoreCase(active.providerId) && !preferredModel.isEmpty())
                        ? preferredModel
                        : (decision.selectedModel != null && !decision.selectedModel.isEmpty()
                                ? decision.selectedModel
                                : (active.displayAccount != null && !active.displayAccount.isEmpty() ? active.displayAccount : active.providerId));
                if (sub != null) sub.setText((active.strategy == studio.ocean.app.providers.model.AuthStrategy.LOCAL ? "Local · " : "Cloud · ") + modelStr);
                if (modelBtn != null) modelBtn.setText(modelStr);
                return;
            }
        } catch (Throwable ignored) {}

        // Check legacy BYOK
        if (byokManager != null && byokManager.isVerified()) {
            String presetLabel = "auto".equals(selectedModelPreset) ? "Auto" :
                    "gemini".equals(selectedModelPreset) ? "Gemini Flash" :
                    "claude".equals(selectedModelPreset) ? "Claude Sonnet" : "GPT-4o";
            String model = byokManager.getModel();
            if (sub != null) sub.setText(presetLabel + " · " + model);
            if (modelBtn != null) modelBtn.setText(model);
            return;
        }

        // Default: Not configured
        if (sub != null) sub.setText("Connect Provider");
        if (modelBtn != null) modelBtn.setText("Providers");
    }

    private void recordRecentChat(String prompt) {
        if (prompt == null || prompt.isEmpty()) return;
        String title = prompt.length() > 48 ? prompt.substring(0, 45) + "…" : prompt;
        try {
            JSONArray arr = new JSONArray(getSharedPreferences(RECENT_PREFS, MODE_PRIVATE).getString(RECENT_KEY, "[]"));
            JSONArray next = new JSONArray();
            next.put(title);
            for (int i = 0; i < arr.length() && next.length() < 6; i++) {
                String existing = arr.optString(i, "");
                if (!title.equals(existing)) next.put(existing);
            }
            getSharedPreferences(RECENT_PREFS, MODE_PRIVATE).edit().putString(RECENT_KEY, next.toString()).apply();
            refreshRecentSessions();
        } catch (Exception ignored) {}
    }

    private void refreshRecentSessions() {
        LinearLayout list = findViewById(R.id.recent_sessions_list);
        TextView empty = findViewById(R.id.no_recent_sessions);
        if (list == null || empty == null) return;
        list.removeAllViews();
        JSONArray arr;
        try {
            arr = new JSONArray(getSharedPreferences(RECENT_PREFS, MODE_PRIVATE).getString(RECENT_KEY, "[]"));
        } catch (Exception e) {
            arr = new JSONArray();
        }
        if (arr.length() == 0) {
            list.setVisibility(View.GONE);
            empty.setVisibility(View.VISIBLE);
            empty.setAlpha(1f);
            return;
        }
        empty.setVisibility(View.GONE);
        list.setVisibility(View.VISIBLE);
        for (int i = 0; i < arr.length(); i++) {
            String title = arr.optString(i, "");
            if (title.isEmpty()) continue;
            View row = OceanUi.conversationRowView(this, title, "Tap to reuse in composer");
            row.setOnClickListener(v -> {
                closeDrawer();
                setStarterPrompt(title);
            });
            list.addView(row);
        }
    }
    private void addDivider(LinearLayout parent, int margin) {
        View divider = new View(this); divider.setBackgroundColor(0xFFE5E7EB);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        params.topMargin = dp(margin); params.bottomMargin = dp(margin);
        parent.addView(divider, params);
    }
    private void setAgentBusy(boolean busy) {
        ImageButton button = findViewById(R.id.send_button);
        if (button == null) return;
        button.setImageResource(busy ? R.drawable.ic_stop : R.drawable.ic_send);
        button.setContentDescription(busy ? "Stop request" : getString(R.string.send));
    }
    @Override protected void onDestroy() {
        loadingGeneration++;
        uiHandler.removeCallbacksAndMessages(null);
        if (roboticEyeView != null) {
            try {
                roboticEyeView.onPause();
                roboticEyeView.destroy();
            } catch (Throwable ignored) {}
            roboticEyeView = null;
        }
        if (agentRunner != null) agentRunner.cancel();
        super.onDestroy();
    }

    private void openDrawer() {
        if (drawerOpen || sidebar == null || backdrop == null) return;
        drawerOpen = true;
        sidebar.animate().setListener(null).cancel();
        backdrop.animate().setListener(null).cancel();
        sidebar.setVisibility(View.VISIBLE);
        backdrop.setAlpha(0f);
        backdrop.setVisibility(View.VISIBLE);
        backdrop.animate().alpha(1f).setDuration(190).start();
        sidebar.animate().translationX(0f).setDuration(260).setInterpolator(new DecelerateInterpolator()).start();
        View main = findViewById(R.id.main_content);
        if (main != null) main.animate().translationX(sidebar.getWidth() * 0.08f).setDuration(260).start();
    }

    private void closeDrawer() {
        if (!drawerOpen || sidebar == null || backdrop == null) return;
        drawerOpen = false;
        sidebar.animate().setListener(null).cancel();
        backdrop.animate().setListener(null).cancel();
        backdrop.animate().alpha(0f).setDuration(180).withEndAction(() -> {
            if (!drawerOpen && !agentControlsOpen) backdrop.setVisibility(View.GONE);
        }).start();
        sidebar.animate().translationX(-sidebar.getWidth()).setDuration(220).setInterpolator(new DecelerateInterpolator())
                .setListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator a) {
                        if (!drawerOpen) sidebar.setVisibility(View.GONE);
                        sidebar.animate().setListener(null);
                    }
                }).start();
        View main = findViewById(R.id.main_content);
        if (main != null) main.animate().translationX(0f).setDuration(220).start();
    }

    private void openAgentSearch() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        final EditText query = new EditText(this);
        query.setHint("Filter recent prompts and /commands");
        query.setSingleLine(true);
        query.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0);
        query.setCompoundDrawablePadding(dp(10));
        query.setPadding(dp(14), dp(10), dp(14), dp(10));
        query.setBackgroundResource(R.drawable.composer_background);
        container.addView(query, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final LinearLayout results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        results.setPadding(0, dp(10), 0, 0);
        container.addView(results, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Dialog[] dialogRef = new Dialog[1];
        Runnable renderResults = () -> {
            results.removeAllViews();
            String term = query.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            int shown = 0;
            try {
                JSONArray recents = new JSONArray(getSharedPreferences(RECENT_PREFS, MODE_PRIVATE).getString(RECENT_KEY, "[]"));
                for (int i = 0; i < recents.length() && shown < 8; i++) {
                    String title = recents.optString(i, "");
                    if (title.isEmpty() || (!term.isEmpty() && !title.toLowerCase(java.util.Locale.ROOT).contains(term))) continue;
                    LinearLayout row = createHubChooserOption(R.drawable.ic_agent, title, "Recent prompt");
                    row.setOnClickListener(v -> {
                        if (dialogRef[0] != null) dialogRef[0].dismiss();
                        setStarterPrompt(title);
                    });
                    results.addView(row);
                    shown++;
                }
            } catch (Exception ignored) {}
            for (String[] cmd : SLASH_COMMANDS) {
                if (shown >= 12) break;
                if (!term.isEmpty() && !cmd[0].toLowerCase(java.util.Locale.ROOT).contains(term)
                        && !cmd[1].toLowerCase(java.util.Locale.ROOT).contains(term)) continue;
                LinearLayout row = createHubChooserOption(R.drawable.ic_tools, cmd[0], cmd[1]);
                row.setOnClickListener(v -> {
                    if (dialogRef[0] != null) dialogRef[0].dismiss();
                    if (!executeSlashCommand(cmd[0])) setStarterPrompt(cmd[0] + " ");
                });
                results.addView(row);
                shown++;
            }
            if (shown == 0) {
                TextView empty = new TextView(this);
                empty.setText("No matching prompts or commands.");
                empty.setTextSize(13f);
                empty.setTextColor(getColor(R.color.ocean_text_secondary));
                empty.setPadding(dp(4), dp(8), dp(4), dp(8));
                results.addView(empty);
            }
        };
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { renderResults.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        renderResults.run();

        dialogRef[0] = OceanModal.create(this)
                .setTitle("Search")
                .setCustomView(container)
                .setNegativeButton("Close", null)
                .show();
    }

    private void openAgentControls() {
        openAgentControls("model");
    }

    private void openAgentControls(String tab) {
        if (agentControlsDrawer == null || backdrop == null) return;
        if (agentControlsOpen) {
            if (agentControlsPanel != null && tab != null) agentControlsPanel.showTab(tab);
            return;
        }
        if (drawerOpen) closeDrawer();
        agentControlsOpen = true;
        agentControlsDrawer.animate().setListener(null).cancel();
        backdrop.animate().setListener(null).cancel();
        refreshAgentControlsSummary();
        if (agentControlsPanel != null && tab != null) agentControlsPanel.showTab(tab);
        agentControlsDrawer.setVisibility(View.VISIBLE);
        backdrop.setAlpha(0f);
        backdrop.setVisibility(View.VISIBLE);
        backdrop.animate().alpha(1f).setDuration(160).start();
        agentControlsDrawer.post(() -> {
            if (!agentControlsOpen) return;
            int screenWidth = getResources().getDisplayMetrics().widthPixels;
            int width = Math.min((int)(screenWidth * 0.86f), dp(400));
            ViewGroup.LayoutParams p = agentControlsDrawer.getLayoutParams();
            p.width = width;
            agentControlsDrawer.setLayoutParams(p);
            agentControlsDrawer.setTranslationX(width);
            agentControlsDrawer.animate().translationX(0f).setDuration(240).setInterpolator(new DecelerateInterpolator()).start();
        });
    }

    private void closeAgentControls() {
        if (!agentControlsOpen || agentControlsDrawer == null || backdrop == null) return;
        agentControlsOpen = false;
        agentControlsDrawer.animate().setListener(null).cancel();
        backdrop.animate().setListener(null).cancel();
        backdrop.animate().alpha(0f).setDuration(160).withEndAction(() -> {
            if (!drawerOpen && !agentControlsOpen) backdrop.setVisibility(View.GONE);
        }).start();
        agentControlsDrawer.animate().translationX(agentControlsDrawer.getWidth()).setDuration(220).setInterpolator(new DecelerateInterpolator())
                .setListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator a) {
                        if (!agentControlsOpen) agentControlsDrawer.setVisibility(View.GONE);
                        agentControlsDrawer.animate().setListener(null);
                    }
                }).start();
    }

    private void refreshAgentControlsSummary() {
        if (agentControlsPanel != null) agentControlsPanel.refreshSummary();
    }

    private void showModels(View anchor) {
        LinearLayout content=new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL); content.setPadding(18,16,18,16); content.setBackgroundResource(R.drawable.composer_background);
        for(int i=0;i<3;i++){View row=new View(this); row.setBackgroundResource(R.drawable.skeleton_background); LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,(int)(28*getResources().getDisplayMetrics().density)); if(i>0)p.topMargin=(int)(8*getResources().getDisplayMetrics().density); content.addView(row,p);}
        PopupWindow popup=new PopupWindow(content,(int)(270*getResources().getDisplayMetrics().density),ViewGroup.LayoutParams.WRAP_CONTENT,true); popup.setBackgroundDrawable(getDrawable(R.drawable.composer_background)); popup.setElevation(7f); popup.setOutsideTouchable(true); popup.showAsDropDown(anchor,0,-(int)(150*getResources().getDisplayMetrics().density),Gravity.START); content.setAlpha(0f); content.setTranslationY(7f); content.animate().alpha(1f).translationY(0f).setDuration(180).start();
        content.post(() -> { if(!popup.isShowing())return; content.animate().alpha(0f).setDuration(100).withEndAction(() -> { content.removeAllViews(); TextView title=new TextView(this); title.setText(R.string.no_models); title.setTextColor(getColor(R.color.ocean_ink)); title.setTextSize(15); title.setTypeface(null, Typeface.BOLD); TextView detail=new TextView(this); detail.setText(R.string.connect_models); detail.setTextColor(getColor(R.color.ocean_muted)); detail.setTextSize(13); detail.setPadding(0,8,0,0); content.addView(title); content.addView(detail); content.animate().alpha(1f).setDuration(150).start(); }).start(); });
    }

    private String lastSharedChatSig = "";

    private void recordSharedMainEntry(String role, String toolName, String text) {
        try {
            OceanSharedChatStore store = OceanSharedChatStore.getInstance(this);
            OceanSharedChatStore.Entry entry = store.append(role, "main", toolName, text);
            lastSharedChatSig = entry.id + ":" + store.list().size();
        } catch (Throwable ignored) {}
    }

    @Override protected void onResume() {
        super.onResume();
        updateTopModelChip();
        refreshAgentControlsSummary();
        syncMainChatFromSharedStore();
    }

    private void syncMainChatFromSharedStore() {
        if (agentRunner != null && agentRunner.isRunning()) return;
        try {
            java.util.List<OceanSharedChatStore.Entry> entries = OceanSharedChatStore.getInstance(this).list();
            if (entries.isEmpty()) return;
            String sig = entries.get(entries.size() - 1).id + ":" + entries.size();
            if (sig.equals(lastSharedChatSig)) return;
            lastSharedChatSig = sig;
            if (contentFrame == null || chatMessagesLayout == null || chatScrollView == null) initChatContainer();
            if (chatMessagesLayout == null || chatScrollView == null) return;
            View home = findViewById(R.id.home_content);
            if (home != null) home.setVisibility(View.GONE);
            setRoboticEyeVisible(false);
            chatScrollView.setVisibility(View.VISIBLE);
            chatMessagesLayout.removeAllViews();
            for (OceanSharedChatStore.Entry e : entries) {
                if ("user".equals(e.role)) {
                    String prefix = "playground".equals(e.source) ? "[Playground] " : "";
                    addUserMessageCard(prefix + e.text);
                } else {
                    LinearLayout card = createAgentResponseCard();
                    OceanShimmerTextView tv = card.findViewWithTag("THOUGHT_VIEW");
                    if (tv != null) tv.setVisibility(View.GONE);
                    TextView rv = card.findViewWithTag("RESPONSE_VIEW");
                    if (rv != null) {
                        rv.setVisibility(View.VISIBLE);
                        if ("error".equals(e.role)) {
                            rv.setTextColor(0xFFB3261E);
                            rv.setText(e.text);
                        } else if ("tool".equals(e.role)) {
                            rv.setTextColor(0xFF0F766E);
                            rv.setTypeface(Typeface.MONOSPACE);
                            rv.setTextSize(11.5f);
                            rv.setText(e.text);
                        } else {
                            rv.setTextColor(getColor(R.color.ocean_text_primary));
                            String prefix = "playground".equals(e.source) ? "[Playground] " : "";
                            try { rv.setText(OceanMessageText.render(prefix + e.text)); }
                            catch (Throwable ignored) { rv.setText(prefix + e.text); }
                        }
                    }
                    chatMessagesLayout.addView(card);
                }
            }
            scrollChatToBottom();
        } catch (Throwable ignored) {}
    }
}
