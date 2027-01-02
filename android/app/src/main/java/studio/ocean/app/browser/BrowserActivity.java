package studio.ocean.app.browser;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import studio.ocean.app.OceanModal;
import studio.ocean.app.R;
import studio.ocean.app.browser.core.NavigationPolicy;
import studio.ocean.app.browser.normal.BrowserHistoryStore;
import studio.ocean.app.browser.secure.SecureBrowserActivity;
import studio.ocean.app.browser.storage.BrowserCookieVaultStore;
import studio.ocean.app.browser.storage.SessionVault;
import studio.ocean.app.providers.ProviderTemplateRegistry;
import studio.ocean.app.providers.ProvidersConnectActivity;
import studio.ocean.app.providers.auth.OceanAuthJsonStore;
import studio.ocean.app.providers.auth.SessionCookieFallback;

/**
 * Normal persistent browser activity (PDF 4 & PDF 5).
 * Preserves persistent history in SQLite (BrowserHistoryStore), multi-tab state with PIN/biometric locking,
 * saved sessions in SessionVault, and standard browsing state.
 * Also supports opt-in Auth Session Capture mode and toggleable Encrypted Cookie Saver (default OFF)
 * backed strictly by Android Keystore AES-256-GCM CredentialVault.
 *
 * CRITICAL RULE: Never wipes or collapses into ephemeral private mode.
 */
public final class BrowserActivity extends AppCompatActivity {

    public static final String EXTRA_INITIAL_URL = "browser_initial_url";
    public static final String EXTRA_AUTH_CAPTURE_ID = "ocean_auth_capture_id";
    public static final String EXTRA_AUTH_CAPTURE_NAME = "ocean_auth_capture_name";
    public static final String EXTRA_AUTH_SUCCESS_PATTERN = "ocean_auth_success_pattern";
    public static final String EXTRA_AUTH_VERIFY_URL = "ocean_auth_verify_url";
    public static final String EXTRA_AUTH_VERIFY_METHOD = "ocean_auth_verify_method";
    public static final String EXTRA_AUTH_API_BASE_URL = "ocean_auth_api_base_url";
    public static final String EXTRA_AUTH_OPT_IN_MIRROR = "ocean_auth_opt_in_mirror";
    public static final String EXTRA_AUTH_AUTO_CAPTURE = "ocean_auth_auto_capture";
    public static final String EXTRA_AUTH_VERIFY_JSON_KEY = "ocean_auth_verify_json_key";
    public static final String EXTRA_AUTH_VERIFY_HTML_MARKER = "ocean_auth_verify_html_marker";
    public static final String EXTRA_OAUTH_REDIRECT_MODE = "ocean_oauth_redirect_mode";
    public static final String EXTRA_OAUTH_LABEL = "ocean_oauth_label";
    public static final String EXTRA_OAUTH_CALLBACK_URL = "ocean_oauth_callback_url";

    private static final String PREF_LOCK = "ocean_browser_security_pref";
    private static final String KEY_PIN = "browser_tab_lock_pin";

    private final List<BrowserTab> tabs = new ArrayList<>();
    private final Deque<BrowserTab> recentlyClosedTabs = new ArrayDeque<>();
    private int currentTabIndex = 0;

    private WebView webView;
    private EditText urlField;
    private ImageView secureIcon;
    private TextView tabBadge;
    private ProgressBar progressBar;
    private LinearLayout errorPanel;
    private TextView errorTitle;
    private TextView errorMessage;
    private LinearLayout authBar;
    private TextView authTitle;
    private TextView authStatus;
    private Button authSaveBtn;
    private CheckBox authMirrorCb;
    private TextView cookieSaverToggle;
    private LinearLayout cookieSavedBar;
    private TextView cookieSavedText;
    private TextView cookieSavedUseBtn;
    private TextView cookieSavedDismissBtn;
    @Nullable private String lastSavedCookieEntryId;
    private boolean urlBarFocused;
    private boolean desktopSite;

    @Nullable private String authCaptureId;
    @Nullable private String authCaptureName;
    @Nullable private String authLoginUrl;
    @Nullable private String authSuccessPattern;
    @Nullable private String authVerifyUrl;
    @Nullable private String authVerifyMethod;
    @Nullable private String authApiBaseUrl;
    @Nullable private String authVerifyJsonKey;
    @Nullable private String authVerifyHtmlMarker;
    private boolean authAutoCapture;
    private boolean authCaptureInFlight;
    private boolean authAutoTried;
    private boolean oauthRedirectMode;
    private boolean oauthCallbackDelivered;
    @Nullable private String oauthLabel;

    @Nullable private BrowserHistoryStore historyStore;
    @Nullable private SessionVault sessionVault;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_browser);

        historyStore = new BrowserHistoryStore(this);
        sessionVault = new SessionVault(this);

        bindViews();
        initAuthCaptureMode(getIntent());
        configureWebView();
        wireActions();

        if (savedInstanceState != null) {
            restoreInstanceState(savedInstanceState);
        } else {
            String initial = getIntent().getStringExtra(EXTRA_INITIAL_URL);
            String startUrl = initial != null && !initial.trim().isEmpty()
                    ? BrowserUrlHelper.normalizeInput(initial)
                    : BrowserUrlHelper.DEFAULT_HOME;
            tabs.add(new BrowserTab(startUrl));
            currentTabIndex = 0;
            loadCurrentTab(false);
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else if (tabs.size() > 1) {
                    closeCurrentTab();
                } else {
                    finish();
                }
            }
        });
    }

    private void bindViews() {
        webView = findViewById(R.id.browser_webview);
        urlField = findViewById(R.id.browser_url);
        secureIcon = findViewById(R.id.browser_secure_icon);
        tabBadge = findViewById(R.id.browser_tab_badge);
        progressBar = findViewById(R.id.browser_progress);
        errorPanel = findViewById(R.id.browser_error_panel);
        errorTitle = findViewById(R.id.browser_error_title);
        errorMessage = findViewById(R.id.browser_error_message);
        authBar = findViewById(R.id.browser_auth_bar);
        authTitle = findViewById(R.id.browser_auth_title);
        authStatus = findViewById(R.id.browser_auth_status);
        authSaveBtn = findViewById(R.id.browser_auth_save_btn);
        authMirrorCb = findViewById(R.id.browser_auth_mirror_cb);
        cookieSaverToggle = findViewById(R.id.browser_cookie_saver_toggle);
        cookieSavedBar = findViewById(R.id.browser_cookie_saved_bar);
        cookieSavedText = findViewById(R.id.browser_cookie_saved_text);
        cookieSavedUseBtn = findViewById(R.id.browser_cookie_saved_use_btn);
        cookieSavedDismissBtn = findViewById(R.id.browser_cookie_saved_dismiss_btn);
        updateCookieSaverToggleUi();
    }

    private void initAuthCaptureMode(@Nullable Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra(EXTRA_OAUTH_REDIRECT_MODE, false)) {
            oauthRedirectMode = true;
            oauthLabel = intent.getStringExtra(EXTRA_OAUTH_LABEL);
            if (oauthLabel == null || oauthLabel.trim().isEmpty()) oauthLabel = "Provider Sign-In";
            if (authBar != null) authBar.setVisibility(View.VISIBLE);
            if (authTitle != null) authTitle.setText("OAuth Sign-In · " + oauthLabel);
            if (authMirrorCb != null) authMirrorCb.setVisibility(View.GONE);
            if (authSaveBtn != null) authSaveBtn.setVisibility(View.GONE);
            if (authStatus != null) {
                authStatus.setText("Sign in inside Ocean Browser. Once redirected to localhost or ocean://, Ocean captures the callback automatically.");
            }
            return;
        }
        String id = intent.getStringExtra(EXTRA_AUTH_CAPTURE_ID);
        if (id == null || id.trim().isEmpty()) return;
        authCaptureId = id.trim();
        authCaptureName = intent.getStringExtra(EXTRA_AUTH_CAPTURE_NAME);
        if (authCaptureName == null || authCaptureName.trim().isEmpty()) authCaptureName = authCaptureId;
        authLoginUrl = intent.getStringExtra(EXTRA_INITIAL_URL);
        authSuccessPattern = intent.getStringExtra(EXTRA_AUTH_SUCCESS_PATTERN);
        authVerifyUrl = intent.getStringExtra(EXTRA_AUTH_VERIFY_URL);
        authVerifyMethod = intent.getStringExtra(EXTRA_AUTH_VERIFY_METHOD);
        if (authVerifyMethod == null || authVerifyMethod.trim().isEmpty()) {
            authVerifyMethod = ProviderTemplateRegistry.VERIFY_COOKIE_SESSION;
        }
        authApiBaseUrl = intent.getStringExtra(EXTRA_AUTH_API_BASE_URL);
        authVerifyJsonKey = intent.getStringExtra(EXTRA_AUTH_VERIFY_JSON_KEY);
        authVerifyHtmlMarker = intent.getStringExtra(EXTRA_AUTH_VERIFY_HTML_MARKER);
        authAutoCapture = intent.getBooleanExtra(EXTRA_AUTH_AUTO_CAPTURE, false);
        boolean mirror = intent.getBooleanExtra(EXTRA_AUTH_OPT_IN_MIRROR,
                OceanAuthJsonStore.isCookieMirrorEnabled(this));

        if (authBar != null) authBar.setVisibility(View.VISIBLE);
        if (authTitle != null) authTitle.setText("Sign in: " + authCaptureName);
        if (authMirrorCb != null) authMirrorCb.setChecked(mirror);
        if (authStatus != null) {
            authStatus.setText("Sign in to " + authCaptureName + ". Cookies are read only after login and sealed in Android Keystore (AES-256-GCM).");
        }
        if (authSaveBtn != null) {
            authSaveBtn.setOnClickListener(v -> captureAndVerifyAuthSession(true));
        }
    }

    private void wireActions() {
        findViewById(R.id.browser_close).setOnClickListener(v -> finish());
        findViewById(R.id.browser_nav_back).setOnClickListener(v -> {
            if (webView.canGoBack()) webView.goBack();
        });
        findViewById(R.id.browser_nav_forward).setOnClickListener(v -> {
            if (webView.canGoForward()) webView.goForward();
        });
        findViewById(R.id.browser_nav_refresh).setOnClickListener(v -> webView.reload());
        findViewById(R.id.browser_nav_home).setOnClickListener(v -> navigateTo(BrowserUrlHelper.DEFAULT_HOME));
        findViewById(R.id.browser_menu).setOnClickListener(this::showBrowserMenu);
        if (cookieSaverToggle != null) {
            cookieSaverToggle.setOnClickListener(v -> onToggleCookieSaverClicked());
        }
        if (cookieSavedDismissBtn != null) {
            cookieSavedDismissBtn.setOnClickListener(v -> {
                if (cookieSavedBar != null) cookieSavedBar.setVisibility(View.GONE);
            });
        }
        if (cookieSavedUseBtn != null) {
            cookieSavedUseBtn.setOnClickListener(v -> {
                if (lastSavedCookieEntryId != null && !lastSavedCookieEntryId.isEmpty()) {
                    openSavedSessionInProviders(lastSavedCookieEntryId);
                }
            });
        }
        tabBadge.setOnClickListener(v -> showTabSwitcher());
        findViewById(R.id.browser_error_retry).setOnClickListener(v -> {
            hideError();
            webView.reload();
        });

        urlField.setOnFocusChangeListener((v, hasFocus) -> urlBarFocused = hasFocus);
        urlField.setOnEditorActionListener((v, actionId, event) -> {
            String text = urlField.getText().toString();
            navigateTo(BrowserUrlHelper.normalizeInput(text));
            urlField.clearFocus();
            return true;
        });
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportMultipleWindows(!oauthRedirectMode);
        settings.setJavaScriptCanOpenWindowsAutomatically(oauthRedirectMode);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        if (oauthRedirectMode) {
            settings.setUserAgentString(buildOAuthCompatibleUserAgent(this));
        }

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, true);

        webView.setDownloadListener(downloadListener());
        webView.setWebChromeClient(new OceanBrowserChromeClient(new OceanBrowserChromeClient.Callback() {
            @Override
            public void onProgressChanged(int progress) {
                if (progress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(progress);
                }
            }

            @Override
            public void onReceivedTitle(String title) {
                if (title != null && !title.trim().isEmpty()) {
                    currentTab().title = title.trim();
                }
            }

            @Override
            public void onCreateWindow(WebView view, String url) {
                if (oauthRedirectMode && url != null && !url.isEmpty()) {
                    if (tryInterceptOAuthCallback(Uri.parse(url))) return;
                    navigateTo(url);
                } else {
                    addTab(url);
                }
            }
        }));
        webView.setWebViewClient(new OceanBrowserWebViewClient(new OceanBrowserWebViewClient.Callback() {
            @Override
            public boolean shouldInterceptOAuthCallback(Uri uri) {
                return tryInterceptOAuthCallback(uri);
            }

            @Override
            public void onPageStarted(String url) {
                if (url != null) {
                    try {
                        if (tryInterceptOAuthCallback(Uri.parse(url))) return;
                    } catch (Throwable ignored) {}
                }
                hideError();
                updateUrlBar(url);
                trackAuthPageIfApplicable(url);
                if (BrowserCookieVaultStore.isEnabled(BrowserActivity.this)) {
                    captureIfCookieSaverEnabled(url);
                }
            }

            @Override
            public void onPageFinished(String url, boolean failed) {
                progressBar.setVisibility(View.GONE);
                if (url != null) {
                    try {
                        if (tryInterceptOAuthCallback(Uri.parse(url))) return;
                    } catch (Throwable ignored) {}
                }
                if (!failed) {
                    currentTab().url = url;
                    updateUrlBar(url);
                    saveWebState();
                    trackAuthPageIfApplicable(url);
                    if (historyStore != null && authCaptureId == null && !oauthRedirectMode) {
                        historyStore.recordVisit(url, currentTab().title);
                    }
                    if (authCaptureId != null) {
                        handleAuthPageFinished(url);
                    }
                    if (BrowserCookieVaultStore.isEnabled(BrowserActivity.this)) {
                        captureIfCookieSaverEnabled(url);
                    }
                }
                updateTabBadge();
            }

            @Override
            public void onReceivedError(String url, CharSequence description) {
                if (url != null) {
                    try {
                        if (tryInterceptOAuthCallback(Uri.parse(url))) return;
                    } catch (Throwable ignored) {}
                }
                showError(getString(R.string.browser_error_title),
                        getString(R.string.browser_error_message,
                                getString(R.string.browser_load_failed),
                                description == null ? url : description));
            }

            @Override
            public boolean onExternalNavigation(Uri uri) {
                if (tryInterceptOAuthCallback(uri)) return true;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    return true;
                } catch (Exception error) {
                    Toast.makeText(BrowserActivity.this, R.string.browser_no_handler, Toast.LENGTH_SHORT).show();
                    return true;
                }
            }

            @Override
            public void onSslError(SslErrorHandler handler, android.net.http.SslError error) {
                new AlertDialog.Builder(BrowserActivity.this)
                        .setTitle(R.string.browser_ssl_title)
                        .setMessage(getString(R.string.browser_ssl_message, error.getPrimaryError()))
                        .setNegativeButton(android.R.string.cancel, (d, w) -> handler.cancel())
                        .setPositiveButton(R.string.browser_ssl_continue, (d, w) -> handler.proceed())
                        .show();
            }
        }));
    }

    private static String buildOAuthCompatibleUserAgent(@NonNull Context ctx) {
        String ua = WebSettings.getDefaultUserAgent(ctx);
        if (ua == null || ua.isEmpty()) {
            return "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";
        }
        return ua.replace("; wv)", ")")
                .replace("; wv ", " ")
                .replaceAll("\\s*Version/\\d+(?:\\.\\d+)*\\s*", " ")
                .trim();
    }

    private boolean tryInterceptOAuthCallback(@Nullable Uri uri) {
        if (!oauthRedirectMode || uri == null || oauthCallbackDelivered) return false;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath();
        boolean isLoopbackCb = "http".equals(scheme)
                && ("127.0.0.1".equals(host) || "localhost".equals(host))
                && (path.startsWith("/callback") || path.startsWith("/auth/callback") || path.startsWith("/oauth/callback"));
        boolean isOceanCb = "ocean".equals(scheme)
                && ("auth".equals(host) || "gateway".equals(host));
        if (!isLoopbackCb && !isOceanCb) return false;
        String rawQuery = uri.getEncodedQuery() == null ? "" : uri.getEncodedQuery();
        if (!rawQuery.contains("code=") && !rawQuery.contains("error=") && !"gateway".equals(host)) {
            return false;
        }
        oauthCallbackDelivered = true;
        String full = uri.toString();
        CookieManager.getInstance().flush();
        if (getCallingActivity() != null) {
            Intent res = new Intent();
            res.putExtra(EXTRA_OAUTH_CALLBACK_URL, full);
            setResult(RESULT_OK, res);
            Toast.makeText(this, "Authorization captured — completing connection…", Toast.LENGTH_SHORT).show();
            finish();
            return true;
        }
        // Fallback when opened without startActivityForResult: OmniRoute-style Copy URL screen.
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        TextView hint = new TextView(this);
        hint.setText("Copy this callback URL and paste it into Ocean Providers:");
        hint.setTextColor(getColor(R.color.ocean_ink));
        box.addView(hint);
        EditText urlOut = new EditText(this);
        urlOut.setText(full);
        urlOut.setTextSize(12f);
        urlOut.setKeyListener(null);
        urlOut.setTextIsSelectable(true);
        box.addView(urlOut);
        OceanModal.create(this)
                .setTitle("Copy Callback URL")
                .setCustomView(box)
                .setPositiveButton("Copy & Return", v -> {
                    android.content.ClipboardManager cb = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cb != null) cb.setPrimaryClip(android.content.ClipData.newPlainText("OAuth Callback", full));
                    Toast.makeText(this, "Callback URL copied", Toast.LENGTH_SHORT).show();
                    finish();
                })
                .setNegativeButton("Close", v -> finish())
                .show();
        return true;
    }

    private void handleAuthPageFinished(@Nullable String url) {
        if (authCaptureId == null || url == null) return;
        boolean matched = ProviderTemplateRegistry.matchesSuccessUrl(
                authLoginUrl, authSuccessPattern, authVerifyUrl, url);
        if (!matched) {
            if (authStatus != null) {
                authStatus.setTextColor(0xFF8C9AA2);
                authStatus.setText("Waiting for sign-in completion on " + extractDomain(url) + "…");
            }
            return;
        }
        // Highlight Save Session & Connect in mint accent once login completion URL is reached.
        if (authSaveBtn != null) {
            authSaveBtn.setBackgroundColor(0xFF2ED4A7);
            authSaveBtn.setTextColor(0xFF052019);
            authSaveBtn.setText("✓ Save Session & Connect");
        }
        if (authStatus != null) {
            authStatus.setTextColor(0xFF2ED4A7);
            authStatus.setText("Login detected on " + extractDomain(url) + ". Tap 'Save Session & Connect' to verify & encrypt.");
        }
        if (authAutoCapture && !authAutoTried && !authCaptureInFlight) {
            authAutoTried = true;
            captureAndVerifyAuthSession(false);
        }
    }

    private void captureAndVerifyAuthSession(boolean userInitiated) {
        if (authCaptureId == null || authCaptureInFlight) return;
        String currentUrl = webView != null && webView.getUrl() != null ? webView.getUrl() : authLoginUrl;
        CookieManager cm = CookieManager.getInstance();
        cm.flush();
        String c1 = currentUrl != null ? cm.getCookie(currentUrl) : null;
        String c2 = (authVerifyUrl != null && !authVerifyUrl.isEmpty()) ? cm.getCookie(authVerifyUrl) : null;
        String c3 = (authApiBaseUrl != null && !authApiBaseUrl.isEmpty()) ? cm.getCookie(authApiBaseUrl) : null;
        String merged = SessionCookieFallback.mergeCookies(c1, c2, c3);
        String clean = SessionCookieFallback.sanitizeCredential(merged);
        if (clean == null) {
            if (userInitiated && authStatus != null) {
                authStatus.setTextColor(0xFFEF4444);
                authStatus.setText("No authenticated session cookies found yet for this origin. Finish signing in first.");
            }
            return;
        }

        final String verifyTarget = (authVerifyUrl != null && !authVerifyUrl.trim().isEmpty())
                ? authVerifyUrl.trim()
                : (currentUrl != null ? currentUrl : "");
        final String verifyMode = authVerifyMethod != null
                ? authVerifyMethod : ProviderTemplateRegistry.VERIFY_COOKIE_SESSION;
        final boolean mirrorOptIn = authMirrorCb != null && authMirrorCb.isChecked();

        authCaptureInFlight = true;
        if (authSaveBtn != null) {
            authSaveBtn.setEnabled(false);
            authSaveBtn.setText("Verifying…");
        }
        if (authStatus != null) {
            authStatus.setTextColor(0xFF8C9AA2);
            authStatus.setText("Verifying live session with " + extractDomain(verifyTarget) + " (no redirects accepted)…");
        }

        new Thread(() -> {
            SessionCookieFallback.VerifyResult res = SessionCookieFallback.verifyLive(
                    verifyTarget, clean, verifyMode, authVerifyJsonKey, authVerifyHtmlMarker);
            runOnUiThread(() -> {
                authCaptureInFlight = false;
                if (!res.ok) {
                    if (authSaveBtn != null) {
                        authSaveBtn.setEnabled(true);
                        authSaveBtn.setText("Save Session & Connect");
                    }
                    if (authStatus != null) {
                        authStatus.setTextColor(0xFFEF4444);
                        authStatus.setText("✗ " + res.message);
                    }
                    return;
                }
                try {
                    SessionCookieFallback.saveEncryptedConnection(
                            BrowserActivity.this,
                            authCaptureId,
                            authCaptureName != null ? authCaptureName : authCaptureId,
                            authApiBaseUrl,
                            verifyTarget,
                            clean,
                            verifyMode,
                            mirrorOptIn
                    );
                    Toast.makeText(BrowserActivity.this,
                            (authCaptureName != null ? authCaptureName : authCaptureId) + " connected (encrypted)",
                            Toast.LENGTH_SHORT).show();
                    Intent result = new Intent();
                    result.putExtra(EXTRA_AUTH_CAPTURE_ID, authCaptureId);
                    setResult(RESULT_OK, result);
                    finish();
                } catch (SecurityException se) {
                    if (authSaveBtn != null) {
                        authSaveBtn.setEnabled(true);
                        authSaveBtn.setText("Save Session & Connect");
                    }
                    if (authStatus != null) {
                        authStatus.setTextColor(0xFFEF4444);
                        authStatus.setText("✗ Keystore unavailable (fail-closed): " + se.getMessage());
                    }
                }
            });
        }, "ocean-webview-session-verify").start();
    }

    private DownloadListener downloadListener() {
        return (url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                String file = URLUtil.guessFileName(url, contentDisposition, mimeType);
                android.app.DownloadManager.Request request =
                        new android.app.DownloadManager.Request(Uri.parse(url));
                request.setMimeType(mimeType);
                request.setDescription(getString(R.string.browser_download_description));
                request.setTitle(file);
                request.setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                android.app.DownloadManager manager =
                        (android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                if (manager != null) {
                    manager.enqueue(request);
                    Toast.makeText(this, R.string.browser_download_started, Toast.LENGTH_SHORT).show();
                }
            } catch (Exception error) {
                Toast.makeText(this, R.string.browser_download_failed, Toast.LENGTH_SHORT).show();
            }
        };
    }

    private void showBrowserMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.inflate(R.menu.menu_browser);
        menu.getMenu().findItem(R.id.browser_menu_desktop).setChecked(desktopSite);
        menu.getMenu().findItem(R.id.browser_menu_cookie_saver).setChecked(BrowserCookieVaultStore.isEnabled(this));
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.browser_menu_desktop) {
                desktopSite = !desktopSite;
                currentTab().desktopSite = desktopSite;
                applyDesktopMode();
                webView.reload();
                return true;
            }
            if (id == R.id.browser_menu_cookie_saver) {
                onToggleCookieSaverClicked();
                return true;
            }
            if (id == R.id.browser_menu_manage_cookie_vault) {
                showManageSavedCookieVaultSheet();
                return true;
            }
            if (id == R.id.browser_menu_share) {
                String url = currentTab().url;
                if (url == null || url.isEmpty()) return true;
                startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, url), getString(R.string.browser_share)));
                return true;
            }
            if (id == R.id.browser_menu_external) {
                String url = currentTab().url;
                if (url != null && !url.isEmpty()) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception error) {
                        Toast.makeText(this, R.string.browser_no_handler, Toast.LENGTH_SHORT).show();
                    }
                }
                return true;
            }
            if (id == R.id.browser_menu_new_tab) {
                addTab(BrowserUrlHelper.DEFAULT_HOME);
                return true;
            }
            if (id == R.id.browser_menu_history) {
                showHistoryScreen();
                return true;
            }
            if (id == R.id.browser_menu_saved_sessions) {
                showSavedSessionsDialog();
                return true;
            }
            if (id == R.id.browser_menu_save_session) {
                promptSaveSession();
                return true;
            }
            if (id == R.id.browser_menu_open_private) {
                startActivity(new Intent(this, SecureBrowserActivity.class));
                return true;
            }
            return false;
        });
        menu.show();
    }

    // ==============================================================
    // Toggleable Encrypted Cookie Saver & Session Detector (default OFF)
    // ==============================================================

    private void updateCookieSaverToggleUi() {
        if (cookieSaverToggle == null) return;
        boolean on = BrowserCookieVaultStore.isEnabled(this);
        cookieSaverToggle.setText(on ? R.string.browser_cookie_saver_on : R.string.browser_cookie_saver_off);
        if (on) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(16f * getResources().getDisplayMetrics().density);
            bg.setColor(0xFF0E2923);
            bg.setStroke((int) Math.max(1f, getResources().getDisplayMetrics().density), 0xFF2ED4A7);
            cookieSaverToggle.setBackground(bg);
            cookieSaverToggle.setTextColor(0xFF2ED4A7);
        } else {
            cookieSaverToggle.setBackgroundResource(R.drawable.model_chip_background);
            cookieSaverToggle.setTextColor(getColor(R.color.ocean_muted));
        }
    }

    private void onToggleCookieSaverClicked() {
        if (BrowserCookieVaultStore.isEnabled(this)) {
            BrowserCookieVaultStore.setEnabled(this, false);
            updateCookieSaverToggleUi();
            Toast.makeText(this, "Cookie Saver OFF — existing encrypted sessions kept until wiped", Toast.LENGTH_SHORT).show();
            return;
        }
        OceanModal.create(this)
                .setTitle("Enable Encrypted Cookie Saver?")
                .setExplanation("While ON, Ocean Browser automatically detects authenticated session cookies (and any OAuth client_id / client_secret params on auth redirects) and seals them strictly inside Android Keystore (AES-256-GCM) on your device.\n\n"
                        + "• Plaintext cookies are never logged or shown in UI.\n"
                        + "• Public/tracking-only cookies (_ga, _fbp, __cf_bm) are ignored.\n"
                        + "• Optional 0600 ~/auth.json mirror is written ONLY if you opted in.\n"
                        + "• Turning Cookie Saver OFF immediately stops new captures while keeping already-saved sessions encrypted until you wipe them.")
                .setPositiveButton("Enable Cookie Saver", v -> {
                    BrowserCookieVaultStore.setEnabled(this, true);
                    updateCookieSaverToggleUi();
                    Toast.makeText(this, "Cookie Saver ON (encrypted on-device only)", Toast.LENGTH_SHORT).show();
                    String cur = webView != null ? webView.getUrl() : null;
                    if (cur != null && !cur.isEmpty()) {
                        captureIfCookieSaverEnabled(cur);
                    }
                })
                .setNegativeButton("Keep OFF", null)
                .show();
    }

    private void trackAuthPageIfApplicable(@Nullable String url) {
        if (url == null || tabs.isEmpty()) return;
        try {
            URI u = URI.create(url.trim());
            String path = u.getPath() == null ? "/" : u.getPath().toLowerCase(Locale.ROOT);
            if (ProviderTemplateRegistry.isAuthPath(path)
                    || path.contains("/authenticate")
                    || path.contains("/signup")) {
                currentTab().lastAuthPageUrl = url.trim();
            }
        } catch (Throwable ignored) {}
    }

    private void captureIfCookieSaverEnabled(@Nullable String url) {
        if (url == null || !BrowserCookieVaultStore.isEnabled(this)) return;
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://127.0.0.1:") && !lower.startsWith("http://localhost:")) {
            return;
        }
        try {
            String path = "";
            try { path = URI.create(url.trim()).getPath(); } catch (Throwable ignored) {}
            String origin = BrowserCookieVaultStore.extractOrigin(url);
            String lastAuth = currentTab().lastAuthPageUrl;
            boolean fromAuthTransition = lastAuth != null
                    && BrowserCookieVaultStore.hostsMatch(lastAuth, url)
                    && !ProviderTemplateRegistry.isAuthPath(path);

            CookieManager cm = CookieManager.getInstance();
            cm.flush();
            String cPage = cm.getCookie(url);
            String cOrigin = (!origin.isEmpty() && !origin.equals(url)) ? cm.getCookie(origin) : null;
            String mergedCookies = SessionCookieFallback.mergeCookies(cOrigin, cPage);

            String oauthMeta = BrowserCookieVaultStore.extractOAuthMetaFromUrl(url);
            if (lastAuth != null) {
                String fromAuthUrl = BrowserCookieVaultStore.extractOAuthMetaFromUrl(lastAuth);
                oauthMeta = BrowserCookieVaultStore.mergeOAuthMeta(fromAuthUrl, oauthMeta);
            }

            BrowserCookieVaultStore.SaveResult res = BrowserCookieVaultStore.saveOrRotate(
                    this,
                    origin,
                    lastAuth != null ? lastAuth : origin,
                    url,
                    mergedCookies,
                    oauthMeta,
                    fromAuthTransition
            );
            if (res.saved && res.entry != null) {
                lastSavedCookieEntryId = res.entry.id;
                showCookieSavedBanner(res.entry, res.rotated);
            }
            captureSessionJsonIfAuthEndpoint(url, origin, lastAuth != null ? lastAuth : origin);
        } catch (SecurityException se) {
            Toast.makeText(this, "Cookie Saver skipped: Keystore unavailable (fail-closed)", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {}
    }

    private void captureSessionJsonIfAuthEndpoint(@NonNull String url, @NonNull String origin, @NonNull String loginUrl) {
        if (!BrowserCookieVaultStore.isEnabled(this) || webView == null) return;
        String path;
        try {
            URI u = URI.create(url.trim());
            path = u.getPath() == null ? "" : u.getPath().toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return;
        }
        if (!path.equals("/api/auth/session") && !path.equals("/auth/session")
                && !path.equals("/oauth/token") && !path.equals("/api/v1/user")
                && !path.equals("/v1/users/authenticated")) return;
        webView.evaluateJavascript("(function(){try{var c=document.querySelector('meta[name=\"csrf-token\"]');return JSON.stringify({t:document.body?document.body.innerText:'',csrf:c?c.getAttribute('content'):''});}catch(e){return '';}})()", raw -> {
            if (!BrowserCookieVaultStore.isEnabled(BrowserActivity.this) || raw == null || raw.length() < 10 || raw.length() > 131072) return;
            try {
                String decoded = new org.json.JSONTokener(raw).nextValue().toString();
                org.json.JSONObject env = new org.json.JSONObject(decoded);
                String text = env.optString("t", "").trim();
                String csrf = env.optString("csrf", "").trim();
                org.json.JSONObject wrapper = new org.json.JSONObject();
                boolean hasAny = false;
                if (!csrf.isEmpty()) {
                    wrapper.put("csrf_token", csrf);
                    hasAny = true;
                }
                if (text.startsWith("{") && text.endsWith("}")) {
                    org.json.JSONObject obj = new org.json.JSONObject(text);
                    boolean hasAuthKey = obj.has("user") || obj.has("accessToken") || obj.has("access_token")
                            || obj.has("id_token") || obj.has("refresh_token")
                            || obj.has("session") || obj.has("token")
                            || obj.has("client_id") || obj.has("clientId")
                            || obj.has("client_secret") || obj.has("clientSecret")
                            || (obj.has("id") && obj.has("name"));
                    if (hasAuthKey) {
                        wrapper.put("session_json", text);
                        if (obj.has("client_id")) wrapper.put("client_id", obj.optString("client_id", ""));
                        if (obj.has("clientId")) wrapper.put("client_id", obj.optString("clientId", ""));
                        if (obj.has("client_secret")) wrapper.put("client_secret", obj.optString("client_secret", ""));
                        if (obj.has("clientSecret")) wrapper.put("client_secret", obj.optString("clientSecret", ""));
                        if (obj.has("access_token")) wrapper.put("access_token", obj.optString("access_token", ""));
                        if (obj.has("accessToken")) wrapper.put("access_token", obj.optString("accessToken", ""));
                        if (obj.has("id_token")) wrapper.put("id_token", obj.optString("id_token", ""));
                        if (obj.has("refresh_token")) wrapper.put("refresh_token", obj.optString("refresh_token", ""));
                        if (obj.has("redirect_uri")) wrapper.put("redirect_uri", obj.optString("redirect_uri", ""));
                        if (obj.has("scope")) wrapper.put("scope", obj.optString("scope", ""));
                        if (obj.has("token_url")) wrapper.put("token_url", obj.optString("token_url", ""));
                        if (obj.has("authorize_url")) wrapper.put("authorize_url", obj.optString("authorize_url", ""));
                        hasAny = true;
                    }
                }
                if (!hasAny) return;
                BrowserCookieVaultStore.SaveResult res = BrowserCookieVaultStore.saveOrRotate(
                        BrowserActivity.this, origin, loginUrl, url, null, wrapper.toString(), true);
                if (res.saved && res.entry != null) {
                    lastSavedCookieEntryId = res.entry.id;
                    showCookieSavedBanner(res.entry, res.rotated);
                }
            } catch (Throwable ignored) {}
        });
    }

    private void showCookieSavedBanner(@NonNull BrowserCookieVaultStore.SavedEntry entry, boolean rotated) {
        if (cookieSavedBar == null || cookieSavedText == null) return;
        String verb = rotated ? "↻ Updated encrypted session for " : "✓ Saved encrypted session for ";
        String extra = entry.hasClientId || entry.hasClientSecret ? " (+ OAuth client)"
                : (entry.hasAuthToken ? " (+ token)" : (entry.hasOAuthMeta ? " (+ OAuth meta)" : ""));
        cookieSavedText.setText(verb + entry.domain + extra);
        cookieSavedBar.setVisibility(View.VISIBLE);
    }

    private void openSavedSessionInProviders(@NonNull String entryId) {
        Intent i = new Intent(this, ProvidersConnectActivity.class);
        i.putExtra(ProvidersConnectActivity.EXTRA_PREFILL_SAVED_SESSION_ID, entryId);
        startActivity(i);
    }

    private void showManageSavedCookieVaultSheet() {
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

        TextView title = new TextView(this);
        title.setText("Saved Browser Sessions & OAuth");
        title.setTextColor(getColor(R.color.ocean_ink));
        title.setTextSize(18f);
        title.setTypeface(null, Typeface.BOLD);
        sheet.addView(title);

        boolean saverOn = BrowserCookieVaultStore.isEnabled(this);
        TextView subtitle = new TextView(this);
        subtitle.setText("Cookie Saver: " + (saverOn ? "ON" : "OFF")
                + " · Cookies, Client ID, Client Secret, Auth Tokens & endpoints are sealed strictly inside Android Keystore (AES-256-GCM). Raw secret values are never shown.");
        subtitle.setTextColor(getColor(R.color.ocean_muted));
        subtitle.setTextSize(11.5f);
        subtitle.setPadding(0, (int) (4 * density), 0, (int) (12 * density));
        sheet.addView(subtitle);

        Button toggleBtn = new Button(this);
        toggleBtn.setAllCaps(false);
        toggleBtn.setText(saverOn ? "Turn Cookie Saver OFF" : "Turn Cookie Saver ON");
        toggleBtn.setBackgroundResource(saverOn ? R.drawable.button_secondary : R.drawable.primary_button_background);
        toggleBtn.setTextColor(getColor(saverOn ? R.color.ocean_ink : R.color.ocean_background));
        toggleBtn.setOnClickListener(v -> {
            dialog.dismiss();
            onToggleCookieSaverClicked();
        });
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (44 * density));
        tLp.bottomMargin = (int) (12 * density);
        sheet.addView(toggleBtn, tLp);

        List<BrowserCookieVaultStore.SavedEntry> entries = BrowserCookieVaultStore.listAll(this);
        if (entries.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No encrypted browser sessions saved yet.");
            empty.setTextColor(getColor(R.color.ocean_muted));
            empty.setTextSize(13f);
            empty.setPadding(0, (int) (8 * density), 0, (int) (14 * density));
            sheet.addView(empty);
        } else {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            for (BrowserCookieVaultStore.SavedEntry e : entries) {
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackgroundResource(R.drawable.auth_field_background);
                int cp = (int) (12 * density);
                card.setPadding(cp, cp, cp, cp);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                cLp.bottomMargin = (int) (10 * density);

                TextView dom = new TextView(this);
                dom.setText(e.domain);
                dom.setTextColor(getColor(R.color.ocean_ink));
                dom.setTextSize(14f);
                dom.setTypeface(null, Typeface.BOLD);
                card.addView(dom);

                TextView flags = new TextView(this);
                flags.setText(e.sealedFieldsSummary());
                flags.setTextColor(0xFF0F766E);
                flags.setTextSize(11f);
                flags.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                flags.setPadding(0, (int) (3 * density), 0, (int) (2 * density));
                card.addView(flags);

                TextView meta = new TextView(this);
                String loginStr = e.loginUrl.isEmpty() ? e.origin : e.loginUrl;
                String ts = e.capturedAtMs > 0 ? fmt.format(new Date(e.capturedAtMs)) : "unknown";
                meta.setText("Login: " + loginStr + "\nSaved: " + ts + " · Sealed in Keystore (raw values hidden)");
                meta.setTextColor(getColor(R.color.ocean_muted));
                meta.setTextSize(11f);
                meta.setPadding(0, (int) (2 * density), 0, (int) (8 * density));
                card.addView(meta);

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);

                Button useBtn = new Button(this);
                useBtn.setAllCaps(false);
                useBtn.setText("Use");
                useBtn.setTextSize(11.5f);
                useBtn.setBackgroundResource(R.drawable.primary_button_background);
                useBtn.setTextColor(getColor(R.color.ocean_background));
                useBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    openSavedSessionInProviders(e.id);
                });
                LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1f);
                uLp.setMarginEnd((int) (6 * density));
                row.addView(useBtn, uLp);

                Button editBtn = new Button(this);
                editBtn.setAllCaps(false);
                editBtn.setText("OAuth / Keys");
                editBtn.setTextSize(11f);
                editBtn.setBackgroundResource(R.drawable.button_secondary);
                editBtn.setTextColor(getColor(R.color.ocean_ink));
                editBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    showEditSavedOAuthMetaSheet(e);
                });
                LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1.15f);
                eLp.setMarginEnd((int) (6 * density));
                row.addView(editBtn, eLp);

                Button delBtn = new Button(this);
                delBtn.setAllCaps(false);
                delBtn.setText("Delete");
                delBtn.setTextSize(11.5f);
                delBtn.setBackgroundResource(R.drawable.button_secondary);
                delBtn.setTextColor(0xFFEF4444);
                delBtn.setOnClickListener(v -> {
                    BrowserCookieVaultStore.delete(this, e.id);
                    Toast.makeText(this, "Deleted saved session for " + e.domain, Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                    showManageSavedCookieVaultSheet();
                });
                row.addView(delBtn, new LinearLayout.LayoutParams(0, (int) (36 * density), 0.85f));
                card.addView(row);

                sheet.addView(card, cLp);
            }

            Button wipeBtn = new Button(this);
            wipeBtn.setAllCaps(false);
            wipeBtn.setText("Wipe All Saved Sessions");
            wipeBtn.setBackgroundResource(R.drawable.button_secondary);
            wipeBtn.setTextColor(0xFFEF4444);
            wipeBtn.setOnClickListener(v -> {
                BrowserCookieVaultStore.wipeAll(this);
                if (cookieSavedBar != null) cookieSavedBar.setVisibility(View.GONE);
                Toast.makeText(this, "All saved encrypted browser sessions wiped", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            });
            LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (42 * density));
            wLp.topMargin = (int) (4 * density);
            sheet.addView(wipeBtn, wLp);
        }

        Button closeBtn = new Button(this);
        closeBtn.setAllCaps(false);
        closeBtn.setText("Close");
        closeBtn.setBackgroundResource(R.drawable.button_secondary);
        closeBtn.setTextColor(getColor(R.color.ocean_ink));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (42 * density));
        clLp.topMargin = (int) (8 * density);
        sheet.addView(closeBtn, clLp);

        scroll.addView(sheet);
        dialog.setContentView(scroll);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dialog.getWindow().setGravity(Gravity.BOTTOM);
        }
        dialog.show();
    }

    private void showEditSavedOAuthMetaSheet(@NonNull BrowserCookieVaultStore.SavedEntry entry) {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);

        TextView note = new TextView(this);
        note.setText("Leave any field blank to keep its existing sealed value. All values are encrypted in Android Keystore (AES-256-GCM) and never printed in logs.");
        note.setTextColor(getColor(R.color.ocean_muted));
        note.setTextSize(11.5f);
        note.setPadding(0, 0, 0, (int) (10 * density));
        form.addView(note);

        EditText clientIdIn = vaultInput("Client ID" + (entry.hasClientId ? " (already saved)" : ""), false);
        EditText clientSecretIn = vaultInput("Client Secret" + (entry.hasClientSecret ? " (already saved)" : ""), true);
        EditText authTokenIn = vaultInput("Bearer / Access Token" + (entry.hasAuthToken ? " (already saved)" : ""), true);
        EditText redirectIn = vaultInput("Redirect URI (e.g. ocean://auth/callback)", false);
        EditText authUrlIn = vaultInput("Authorize URL (https://...)", false);
        EditText tokenUrlIn = vaultInput("Token URL (https://...)", false);
        EditText scopeIn = vaultInput("Scopes (optional)", false);

        for (EditText et : new EditText[]{clientIdIn, clientSecretIn, authTokenIn, redirectIn, authUrlIn, tokenUrlIn, scopeIn}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (8 * density);
            form.addView(et, lp);
        }

        OceanModal.create(this)
                .setTitle("OAuth & Keys · " + entry.domain)
                .setExplanation("Sealed fields: " + entry.sealedFieldsSummary())
                .setCustomView(form)
                .setPositiveButton("Save Encrypted", v -> {
                    try {
                        org.json.JSONObject obj = new org.json.JSONObject();
                        putIfNotEmpty(obj, "client_id", clientIdIn.getText().toString());
                        putIfNotEmpty(obj, "client_secret", clientSecretIn.getText().toString());
                        putIfNotEmpty(obj, "access_token", authTokenIn.getText().toString());
                        putIfNotEmpty(obj, "redirect_uri", redirectIn.getText().toString());
                        putIfNotEmpty(obj, "authorize_url", authUrlIn.getText().toString());
                        putIfNotEmpty(obj, "token_url", tokenUrlIn.getText().toString());
                        putIfNotEmpty(obj, "scope", scopeIn.getText().toString());
                        if (obj.length() == 0) {
                            Toast.makeText(this, "No new values entered", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        BrowserCookieVaultStore.updateOAuthMeta(this, entry.id, obj);
                        Toast.makeText(this, "Encrypted OAuth/keys updated for " + entry.domain, Toast.LENGTH_SHORT).show();
                        showManageSavedCookieVaultSheet();
                    } catch (SecurityException se) {
                        Toast.makeText(this, "Keystore unavailable (fail-closed)", Toast.LENGTH_LONG).show();
                    } catch (Throwable t) {
                        Toast.makeText(this, "Could not save: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText vaultInput(String hint, boolean secret) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setTextColor(getColor(R.color.ocean_ink));
        et.setHintTextColor(getColor(R.color.ocean_muted));
        et.setTextSize(12.5f);
        et.setSingleLine(true);
        et.setBackgroundResource(R.drawable.auth_field_background);
        int p = (int) (10 * getResources().getDisplayMetrics().density);
        et.setPadding(p, p, p, p);
        if (secret) {
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return et;
    }

    private static void putIfNotEmpty(org.json.JSONObject obj, String key, String raw) throws Exception {
        String v = raw == null ? "" : raw.trim();
        if (!v.isEmpty()) obj.put(key, v);
    }

    /**
     * Proper History screen with search filter, grouped timeline, domain deletion, and scoped clearing (PDF 5 §8, §15).
     */
    private void showHistoryScreen() {
        if (historyStore == null) return;

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(30, 20, 30, 20);

        EditText searchBox = new EditText(this);
        searchBox.setHint("Search browsing history...");
        layout.addView(searchBox);

        ListView listView = new ListView(this);
        layout.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 800));

        final List<BrowserHistoryStore.HistoryItem> activeItems = new ArrayList<>();
        final List<String> displayStrings = new ArrayList<>();
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, displayStrings);
        listView.setAdapter(adapter);

        Runnable refreshList = () -> {
            displayStrings.clear();
            activeItems.clear();
            String q = searchBox.getText().toString().trim();
            if (q.isEmpty()) {
                List<BrowserHistoryStore.HistoryGroup> groups = historyStore.getHistoryGrouped();
                for (BrowserHistoryStore.HistoryGroup g : groups) {
                    displayStrings.add("── " + g.title + " ──");
                    activeItems.add(null);
                    for (BrowserHistoryStore.HistoryItem it : g.items) {
                        displayStrings.add(it.title + "\n" + it.url);
                        activeItems.add(it);
                    }
                }
            } else {
                List<BrowserHistoryStore.HistoryItem> results = historyStore.search(q);
                for (BrowserHistoryStore.HistoryItem it : results) {
                    displayStrings.add(it.title + "\n" + it.url);
                    activeItems.add(it);
                }
            }
            adapter.notifyDataSetChanged();
        };

        refreshList.run();

        searchBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { refreshList.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.browser_history)
                .setView(layout)
                .setNegativeButton(R.string.browser_clear_history, (d, w) -> {
                    showClearHistoryScopeDialog(refreshList);
                })
                .setPositiveButton(android.R.string.ok, null)
                .create();

        listView.setOnItemClickListener((parent, view, position, id) -> {
            BrowserHistoryStore.HistoryItem item = activeItems.get(position);
            if (item != null) {
                dialog.dismiss();
                navigateTo(item.url);
            }
        });

        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            BrowserHistoryStore.HistoryItem item = activeItems.get(position);
            if (item == null) return false;

            String domain = extractDomain(item.url);
            String[] options = {"Open URL", "Delete this item", "Delete all from " + domain};
            new AlertDialog.Builder(this)
                    .setTitle(domain)
                    .setItems(options, (d, which) -> {
                        if (which == 0) {
                            dialog.dismiss();
                            navigateTo(item.url);
                        } else if (which == 1) {
                            historyStore.deleteItem(item.id);
                            refreshList.run();
                        } else if (which == 2) {
                            historyStore.clearDomain(domain);
                            refreshList.run();
                            Toast.makeText(this, "Cleared history for " + domain, Toast.LENGTH_SHORT).show();
                        }
                    })
                    .show();
            return true;
        });

        dialog.show();
    }

    private void showClearHistoryScopeDialog(Runnable onCleared) {
        String[] options = {"Clear Today", "Clear Past 7 Days", "Clear All History"};
        new AlertDialog.Builder(this)
                .setTitle("Clear History Range")
                .setItems(options, (d, which) -> {
                    if (historyStore == null) return;
                    long now = System.currentTimeMillis();
                    if (which == 0) {
                        long dayAgo = now - (24 * 3600 * 1000);
                        historyStore.clearTimeRange(dayAgo, now);
                        Toast.makeText(this, "Cleared today's history", Toast.LENGTH_SHORT).show();
                    } else if (which == 1) {
                        long weekAgo = now - (7 * 24 * 3600 * 1000);
                        historyStore.clearTimeRange(weekAgo, now);
                        Toast.makeText(this, "Cleared past 7 days history", Toast.LENGTH_SHORT).show();
                    } else {
                        historyStore.clearAll();
                        Toast.makeText(this, "All history cleared", Toast.LENGTH_SHORT).show();
                    }
                    if (onCleared != null) onCleared.run();
                })
                .show();
    }

    private String extractDomain(String url) {
        try {
            String host = NavigationPolicy.extractHost(url);
            return host != null ? host : url;
        } catch (Exception e) {
            return url;
        }
    }

    private void showSavedSessionsDialog() {
        if (sessionVault == null) return;
        List<SessionVault.SavedSession> sessions = sessionVault.listSessions();
        if (sessions.isEmpty()) {
            Toast.makeText(this, "No saved sessions found", Toast.LENGTH_SHORT).show();
            return;
        }

        String[] names = new String[sessions.size()];
        for (int i = 0; i < sessions.size(); i++) {
            names[i] = sessions.get(i).name + " (" + sessions.get(i).tabs.size() + " tabs)";
        }

        new AlertDialog.Builder(this)
                .setTitle(R.string.browser_saved_sessions)
                .setItems(names, (d, which) -> {
                    SessionVault.SavedSession chosen = sessions.get(which);
                    promptRestoreChoice(chosen);
                })
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void promptRestoreChoice(SessionVault.SavedSession session) {
        new AlertDialog.Builder(this)
                .setTitle("Restore: " + session.name)
                .setMessage("Choose how to restore this session (" + session.tabs.size() + " tabs):")
                .setPositiveButton("Replace Current Tabs", (d, w) -> {
                    // Close unpinned tabs
                    tabs.removeIf(t -> !t.pinned);
                    for (SessionVault.SavedTab st : session.tabs) {
                        tabs.add(st.toBrowserTab());
                    }
                    if (tabs.isEmpty()) tabs.add(new BrowserTab(BrowserUrlHelper.DEFAULT_HOME));
                    currentTabIndex = tabs.size() - 1;
                    loadCurrentTab(false);
                    Toast.makeText(this, "Replaced session with " + session.name, Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("Add to Current Tabs", (d, w) -> {
                    for (SessionVault.SavedTab st : session.tabs) {
                        tabs.add(st.toBrowserTab());
                    }
                    currentTabIndex = tabs.size() - 1;
                    loadCurrentTab(false);
                    Toast.makeText(this, "Appended session " + session.name, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void promptSaveSession() {
        if (sessionVault == null) return;
        EditText input = new EditText(this);
        input.setHint("Session name");
        new AlertDialog.Builder(this)
                .setTitle(R.string.browser_save_session)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!name.isEmpty()) {
                        boolean ok = sessionVault.saveSession(name, tabs, "direct");
                        Toast.makeText(this, ok ? "Session saved" : "Failed to save session", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void applyDesktopMode() {
        WebSettings settings = webView.getSettings();
        if (desktopSite) {
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);
            settings.setUserAgentString(
                    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/120.0.0.0 Safari/537.36 OceanDesktop");
        } else {
            settings.setUserAgentString(oauthRedirectMode
                    ? buildOAuthCompatibleUserAgent(this)
                    : WebSettings.getDefaultUserAgent(this));
        }
    }

    private void navigateTo(String url) {
        hideError();
        currentTab().url = url;
        webView.loadUrl(url);
        updateUrlBar(url);
    }

    private void updateUrlBar(String url) {
        if (urlBarFocused) return;
        urlField.setText(url == null ? "" : url);
        secureIcon.setImageResource(BrowserUrlHelper.isSecureUrl(url)
                ? R.drawable.ic_lock_secure : R.drawable.ic_lock_insecure);
    }

    private void showError(CharSequence title, CharSequence message) {
        errorTitle.setText(title);
        errorMessage.setText(message);
        errorPanel.setVisibility(View.VISIBLE);
    }

    private void hideError() {
        errorPanel.setVisibility(View.GONE);
    }

    private BrowserTab currentTab() {
        return tabs.get(currentTabIndex);
    }

    private void addTab(String rawUrl) {
        saveWebState();
        String url = BrowserUrlHelper.normalizeInput(rawUrl);
        tabs.add(new BrowserTab(url));
        currentTabIndex = tabs.size() - 1;
        loadCurrentTab(false);
    }

    /**
     * Enhanced Tab Switcher with real Pin/Unpin, Lock/Unlock, and authentication gating (PDF 5 §8).
     */
    private void showTabSwitcher() {
        String[] labels = new String[tabs.size()];
        for (int i = 0; i < tabs.size(); i++) {
            BrowserTab tab = tabs.get(i);
            String title = tab.title == null || tab.title.isEmpty() ? tab.url : tab.title;
            String prefix = (i == currentTabIndex ? "• " : "")
                    + (tab.pinned ? "[Pinned 📌] " : "")
                    + (tab.locked ? "[Locked 🔒] " : "");
            labels[i] = prefix + title;
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(R.string.browser_tabs_title)
                .setItems(labels, (dialog, which) -> {
                    BrowserTab tab = tabs.get(which);
                    if (tab.locked) {
                        challengeTabUnlock(which);
                    } else {
                        switchToTab(which);
                    }
                })
                .setPositiveButton(R.string.browser_new_tab, (d, w) -> addTab(BrowserUrlHelper.DEFAULT_HOME))
                .setNeutralButton("Tab Options", (d, w) -> showTabOptionsDialog());

        if (!recentlyClosedTabs.isEmpty()) {
            builder.setNegativeButton(R.string.browser_reopen_tab, (d, w) -> reopenLastClosedTab());
        }
        builder.show();
    }

    private void showTabOptionsDialog() {
        String[] tabNames = new String[tabs.size()];
        for (int i = 0; i < tabs.size(); i++) {
            BrowserTab t = tabs.get(i);
            tabNames[i] = (t.pinned ? "📌 " : "") + (t.locked ? "🔒 " : "") + (t.title.isEmpty() ? t.url : t.title);
        }

        new AlertDialog.Builder(this)
                .setTitle("Select Tab to Configure")
                .setItems(tabNames, (d, which) -> {
                    BrowserTab target = tabs.get(which);
                    String pinAction = target.pinned ? "Unpin Tab" : "Pin Tab";
                    String lockAction = target.locked ? "Unlock Tab" : "Lock Tab (PIN Protected)";
                    String closeAction = "Close Tab";

                    new AlertDialog.Builder(this)
                            .setTitle("Configure Tab " + (which + 1))
                            .setItems(new String[]{pinAction, lockAction, closeAction}, (d2, act) -> {
                                if (act == 0) {
                                    target.pinned = !target.pinned;
                                    Toast.makeText(this, target.pinned ? "Tab pinned" : "Tab unpinned", Toast.LENGTH_SHORT).show();
                                    updateTabBadge();
                                } else if (act == 1) {
                                    if (target.locked) {
                                        // Require unlock to remove lock
                                        challengePin(entered -> {
                                            if (entered) {
                                                target.locked = false;
                                                Toast.makeText(this, "Tab unlocked", Toast.LENGTH_SHORT).show();
                                            }
                                        });
                                    } else {
                                        ensurePinSet(set -> {
                                            if (set) {
                                                target.locked = true;
                                                Toast.makeText(this, "Tab locked with PIN", Toast.LENGTH_SHORT).show();
                                            }
                                        });
                                    }
                                } else if (act == 2) {
                                    if (target.pinned) {
                                        Toast.makeText(this, "Unpin tab before closing", Toast.LENGTH_SHORT).show();
                                    } else {
                                        closeTabAtIndex(which);
                                    }
                                }
                            })
                            .show();
                })
                .show();
    }

    private void challengeTabUnlock(int tabIndex) {
        challengePin(granted -> {
            if (granted) {
                switchToTab(tabIndex);
            } else {
                Toast.makeText(this, "Authentication failed. Tab remains locked.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private interface AuthCallback { void onResult(boolean success); }

    private void challengePin(AuthCallback callback) {
        SharedPreferences sp = getSharedPreferences(PREF_LOCK, Context.MODE_PRIVATE);
        String savedPin = sp.getString(KEY_PIN, null);
        if (savedPin == null) {
            // No PIN yet configured; grant access
            callback.onResult(true);
            return;
        }

        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setHint("Enter 4-digit PIN");

        new AlertDialog.Builder(this)
                .setTitle("Unlock Tab")
                .setMessage("Enter PIN to access this protected tab:")
                .setView(input)
                .setPositiveButton("Unlock", (d, w) -> {
                    String entered = input.getText().toString().trim();
                    if (savedPin.equals(entered)) {
                        callback.onResult(true);
                    } else {
                        callback.onResult(false);
                    }
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> callback.onResult(false))
                .show();
    }

    private void ensurePinSet(AuthCallback callback) {
        SharedPreferences sp = getSharedPreferences(PREF_LOCK, Context.MODE_PRIVATE);
        String savedPin = sp.getString(KEY_PIN, null);
        if (savedPin != null && !savedPin.isEmpty()) {
            callback.onResult(true);
            return;
        }

        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setHint("Set 4-digit PIN");

        new AlertDialog.Builder(this)
                .setTitle("Set Security PIN")
                .setMessage("Create a 4-digit PIN to protect locked tabs:")
                .setView(input)
                .setPositiveButton("Save PIN", (d, w) -> {
                    String pin = input.getText().toString().trim();
                    if (pin.length() >= 4) {
                        sp.edit().putString(KEY_PIN, pin).apply();
                        callback.onResult(true);
                    } else {
                        Toast.makeText(this, "PIN must be at least 4 digits", Toast.LENGTH_SHORT).show();
                        callback.onResult(false);
                    }
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> callback.onResult(false))
                .show();
    }

    private void reopenLastClosedTab() {
        if (recentlyClosedTabs.isEmpty()) return;
        BrowserTab restored = recentlyClosedTabs.removeFirst();
        tabs.add(restored);
        currentTabIndex = tabs.size() - 1;
        loadCurrentTab(true);
    }

    private void closeCurrentTab() {
        closeTabAtIndex(currentTabIndex);
    }

    private void closeTabAtIndex(int index) {
        if (tabs.size() <= 1) {
            finish();
            return;
        }
        BrowserTab target = tabs.get(index);
        if (target.pinned) {
            Toast.makeText(this, "Tab is pinned", Toast.LENGTH_SHORT).show();
            return;
        }
        BrowserTab removed = tabs.remove(index);
        recentlyClosedTabs.addFirst(removed.copy());
        while (recentlyClosedTabs.size() > 15) {
            recentlyClosedTabs.removeLast();
        }
        if (currentTabIndex >= tabs.size()) currentTabIndex = tabs.size() - 1;
        loadCurrentTab(true);
    }

    private void switchToTab(int index) {
        if (index == currentTabIndex || index < 0 || index >= tabs.size()) return;
        saveWebState();
        currentTabIndex = index;
        loadCurrentTab(true);
    }

    private void loadCurrentTab(boolean restoreState) {
        BrowserTab tab = currentTab();
        desktopSite = tab.desktopSite;
        applyDesktopMode();
        hideError();
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        if (restoreState && tab.webState != null) {
            webView.restoreState(tab.webState);
        } else {
            webView.loadUrl(tab.url);
        }
        updateUrlBar(tab.url);
        updateTabBadge();
    }

    private void saveWebState() {
        if (webView == null || tabs.isEmpty()) return;
        Bundle state = new Bundle();
        webView.saveState(state);
        currentTab().webState = state;
        String url = webView.getUrl();
        if (url != null && !url.isEmpty()) currentTab().url = url;
    }

    private void updateTabBadge() {
        tabBadge.setText(String.valueOf(currentTabIndex + 1) + "/" + tabs.size());
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        saveWebState();
        outState.putInt("tab_index", currentTabIndex);
        outState.putInt("tab_count", tabs.size());
        for (int i = 0; i < tabs.size(); i++) {
            BrowserTab tab = tabs.get(i);
            outState.putString("tab_url_" + i, tab.url);
            outState.putString("tab_title_" + i, tab.title);
            outState.putBoolean("tab_desktop_" + i, tab.desktopSite);
            outState.putBoolean("tab_pinned_" + i, tab.pinned);
            outState.putBoolean("tab_locked_" + i, tab.locked);
            if (tab.webState != null) outState.putBundle("tab_state_" + i, tab.webState);
        }
        super.onSaveInstanceState(outState);
    }

    private void restoreInstanceState(Bundle state) {
        int count = state.getInt("tab_count", 1);
        tabs.clear();
        for (int i = 0; i < count; i++) {
            BrowserTab tab = new BrowserTab(state.getString("tab_url_" + i, BrowserUrlHelper.DEFAULT_HOME));
            tab.title = state.getString("tab_title_" + i, "");
            tab.desktopSite = state.getBoolean("tab_desktop_" + i, false);
            tab.pinned = state.getBoolean("tab_pinned_" + i, false);
            tab.locked = state.getBoolean("tab_locked_" + i, false);
            tab.webState = state.getBundle("tab_state_" + i);
            tabs.add(tab);
        }
        currentTabIndex = Math.min(state.getInt("tab_index", 0), tabs.size() - 1);
        loadCurrentTab(true);
    }

    @Override
    protected void onPause() {
        saveWebState();
        webView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
        CookieManager.getInstance().flush();
        updateCookieSaverToggleUi();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.destroy();
        }
        super.onDestroy();
    }
}
