package com.dsh.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;

import com.dsh.bridge.AndroidBridge;
import com.dsh.core.CoreRuntimeState;
import com.dsh.core.CoreServiceLauncher;
import com.dsh.oauth.OAuthManager;
import com.dsh.oauth.OAuthTokenStore;
import com.dsh.runtime.RuntimeManager;
import com.dsh.shell.ShizukuBridge;
import com.dsh.theme.ThemeManager;
import com.dsh.ui.lifecycle.AppLifecycle;
import com.dsh.ui.lifecycle.BackNavigator;
import com.dsh.ui.lifecycle.ThemeRefresher;
import com.dsh.ui.splash.SplashController;
import com.dsh.ui.webview.AgyWebChromeClient;
import com.dsh.ui.webview.DesktopModePrefs;
import com.dsh.ui.webview.WebViewHost;
import com.dsh.util.SensitiveDataRedactor;
import com.dsh.util.ViewParams;

/**
 * Activity host: builds the WebView, starts CoreServerService, shows the
 * three-dot splash until the core UI has rendered, and wires theming/OAuth.
 * All logic lives in the helper classes; this only wires them and polls.
 */
public class MainActivity extends Activity
        implements WebViewHost.Listener, AgyWebChromeClient.FileChooserCallback {

    private static final String TAG = "MainActivity";
    private static final int REQUEST_STORAGE = 100;
    private static final int REQUEST_FILE_CHOOSER = 1002;
    private static final int REQUEST_MEDIA_PERMISSIONS = 1003;
    private static final long SPLASH_TIMEOUT_MS = 60000;
    private static final long POLL_STARTUP_INTERVAL_MS = 50;
    private static final long POLL_READY_INTERVAL_MS = 1000;

    public static volatile MainActivity activeActivity;

    private ValueCallback<Uri[]> filePathCallback;
    private android.webkit.PermissionRequest pendingPermissionRequest;

    private ThemeManager themeManager;
    private OAuthManager oauthManager;
    private RuntimeManager runtimeManager;
    private ShizukuBridge shizukuBridge;
    private AndroidBridge androidBridge;
    private WebViewHost webViewHost;
    private SplashController splash;
    private FrameLayout rootLayout;

    private boolean appLoaded = false;
    private boolean activityResumed = false;
    private boolean pendingWebViewRecovery = false;
    private long pausedAtMs = 0L;
    private long recoveryWindowStartMs = 0L;
    private int recoveryCount = 0;
    private int loadedGeneration = -1;
    private long splashDeadline;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable splashWatchdog = new Runnable() {
        @Override
        public void run() {
            if (appLoaded && !splash.isFatalShown()) {
                Log.w(TAG, "watchdog: auto-dismissing splash after timeout");
                dismissSplash();
            }
        }
    };

    /**
     * Runs for the whole activity life: it drives the splash, loads the app on
     * ready, and keeps watching for a post-ready core death.
     */
    private final Runnable pollServer = new Runnable() {
        @Override
        public void run() {
            watchCore();
            if (activityResumed) {
                handler.postDelayed(this, appLoaded
                        ? POLL_READY_INTERVAL_MS : POLL_STARTUP_INTERVAL_MS);
            }
        }
    };

    private void watchCore() {
        String error = CoreRuntimeState.lastError;
        if (error != null) {
            if (CoreRuntimeState.restarting) {
                splash.showTransient(error);
            } else {
                splash.showFatalError(error);
            }
            return;
        }
        if (CoreRuntimeState.serverUrl != null && webViewHost != null) {
            int generation = CoreRuntimeState.readyGeneration;
            if (!appLoaded || (loadedGeneration > 0 && generation != loadedGeneration)) {
                appLoaded = true;
                loadedGeneration = generation;
                splash.clearFatal();
                if (generation > 1) {
                    splash.showLoading();
                }
                webViewHost.loadApp();
                handler.removeCallbacks(splashWatchdog);
                handler.postDelayed(splashWatchdog, 10000);
            }
            return;
        }
        if (!appLoaded && CoreRuntimeState.serverUrl == null && !splash.isFatalShown()
                && System.currentTimeMillis() > splashDeadline) {
            splash.showFatalError("core did not start within " + (SPLASH_TIMEOUT_MS / 1000) + "s");
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (CoreRuntimeState.serverUrl == null) {
            com.dsh.core.BootMetrics.resetSession();
        }
        activeActivity = this;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        com.dsh.ui.download.FileDownloader.pruneStalePendingBlobsAsync(this);

        themeManager = new ThemeManager(this);
        themeManager.applyToActivity(this);

        // Start CoreServerService BEFORE WebViewHost init so node fork runs in parallel with Chromium startup.
        startCoreService();

        oauthManager = new OAuthManager();
        runtimeManager = new RuntimeManager(this);
        shizukuBridge = new ShizukuBridge(this);
        androidBridge = new AndroidBridge(this, runtimeManager, shizukuBridge, themeManager);
        androidBridge.setActivity(this);
        com.dsh.core.BootMetrics.markWebviewInitStart();
        webViewHost = new WebViewHost(this, themeManager, oauthManager, androidBridge, this);
        com.dsh.core.BootMetrics.markWebviewInitDone();
        webViewHost.setListener(this);

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(themeManager.getBackgroundColor());
        setContentView(rootLayout);

        rootLayout.addView(webViewHost.getWebView(), ViewParams.full());

        splash = new SplashController(this, themeManager, rootLayout);
        splash.setRetryListener(this::retryCore);
        rootLayout.addView(splash.view(), ViewParams.full());
        splash.loadInitial();

        splash.installExitAnimation(this);

        splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
        requestAppPermissions();
    }

    private void startCoreService() {
        try {
            CoreServiceLauncher.start(this);
        } catch (Exception e) {
            showFatalError("cannot start core service: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** Keep the splash visible and replace it with a readable failure message. */
    public void showFatalError(String message) {
        splash.showFatalError(message);
    }

    /** Retry re-runs install + start: stop the service, then start it again. */
    private void retryCore() {
        splash.clearFatal();
        appLoaded = false;
        loadedGeneration = -1;
        splashDeadline = System.currentTimeMillis() + SPLASH_TIMEOUT_MS;
        splash.showLoading();
        CoreServiceLauncher.stop(this);
        com.dsh.install.BootStateStamp.invalidate(this);
        try {
            java.io.File marker = new java.io.File(runtimeManager.getRuntimeDir(), com.dsh.runtime.RuntimePaths.RUNTIME_MARKER);
            if (marker.exists()) {
                marker.delete();
            }
        } catch (Exception ignored) {
        }
        handler.postDelayed(this::startCoreService, 400);
    }

    /**
     * Page load finished, but the Web UI has NOT necessarily painted yet (the
     * app bundle is large), so the splash is NOT dismissed here. Dismissal is
     * driven by web/patches/startup_ready.js -> AndroidBridge.onUiReady().
     */
    @Override
    public void onPageFinished(String url) {
        Log.i(TAG, "onPageFinished " + SensitiveDataRedactor.safeUrl(url));
        if (url != null && (url.contains("127.0.0.1") || url.contains("localhost"))) {
            dismissSplash();
        }
    }

    @Override
    public void onRenderProcessGone(boolean didCrash) {
        handler.post(() -> {
            destroyDeadWebView();
            long now = System.currentTimeMillis();
            if (now - recoveryWindowStartMs > 30_000L) {
                recoveryWindowStartMs = now;
                recoveryCount = 0;
            }
            if (++recoveryCount > 3) {
                Log.e(TAG, "WebView renderer crashed >3 times in 30s; showing fatal error");
                if (splash != null) {
                    splash.showFatalError("WebView renderer crashed repeatedly. Tap Retry to reload.");
                }
                return;
            }
            if (activityResumed) {
                pendingWebViewRecovery = false;
                recreateWebViewAndReload();
            } else {
                pendingWebViewRecovery = true;
            }
        });
    }

    private void destroyDeadWebView() {
        if (webViewHost == null) {
            return;
        }
        WebView wv = webViewHost.getWebView();
        webViewHost = null;
        appLoaded = false;
        loadedGeneration = -1;
        if (wv != null) {
            try {
                wv.stopLoading();
                wv.setWebChromeClient(null);
                wv.setWebViewClient(null);
                wv.setDownloadListener(null);
                android.view.ViewParent parent = wv.getParent();
                if (parent instanceof android.view.ViewGroup) {
                    ((android.view.ViewGroup) parent).removeView(wv);
                }
                wv.destroy();
            } catch (Exception e) {
                Log.w(TAG, "error destroying crashed WebView", e);
            }
        }
    }

    private void recreateWebViewAndReload() {
        if (webViewHost != null || rootLayout == null || isFinishing() || isDestroyed()) {
            return;
        }
        Log.i(TAG, "Recreating WebView after renderer process exit");
        webViewHost = new WebViewHost(this, themeManager, oauthManager, androidBridge, this);
        webViewHost.setListener(this);
        rootLayout.addView(webViewHost.getWebView(), 0, ViewParams.full());
        if (CoreRuntimeState.serverUrl != null) {
            appLoaded = true;
            loadedGeneration = CoreRuntimeState.readyGeneration;
            if (splash != null) {
                splash.clearFatal();
            }
            webViewHost.loadApp();
        }
    }

    public void loadDeepSeekUrl(final String url) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (webViewHost != null && webViewHost.getWebView() != null) {
                    appLoaded = true;
                    loadedGeneration = CoreRuntimeState.readyGeneration;
                    splash.clearFatal();
                    webViewHost.getWebView().loadUrl(url);
                }
            }
        });
    }

    /** Idempotent; called when WebView finishes loading the core UI or on watchdog timeout. */
    public void dismissSplash() {
        handler.removeCallbacks(splashWatchdog);
        Log.i(TAG, "dismissSplash: fading out splashView");
        splash.dismiss();
        com.dsh.core.BootMetrics.markUiPaint();
    }

    public WebView getWebView() {
        return webViewHost != null ? webViewHost.getWebView() : null;
    }

    /** Notifies the WebView when connectivity transitions from offline back to online. */
    public void notifyNetworkOnline() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                WebView wv = getWebView();
                if (wv == null) {
                    return;
                }
                try {
                    wv.evaluateJavascript(
                            "(function(){try{"
                                    + "window.dispatchEvent(new Event('online'));"
                                    + "window.dispatchEvent(new CustomEvent('agy:network-online'));"
                                    + "window.dispatchEvent(new CustomEvent('dsh:network-online'));"
                                    + "}catch(e){}})();",
                            null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public boolean isDesktopMode() {
        return webViewHost != null ? webViewHost.isDesktopMode() : DesktopModePrefs.isDesktopMode(this);
    }

    public void setDesktopMode(boolean enabled) {
        if (webViewHost != null) {
            webViewHost.setDesktopMode(enabled);
        } else {
            DesktopModePrefs.setDesktopMode(this, enabled);
        }
    }

    @Override
    protected void onDestroy() {
        activityResumed = false;
        if (activeActivity == this) {
            activeActivity = null;
        }
        handler.removeCallbacks(splashWatchdog);
        if (splash != null) {
            splash.destroy();
        }
        com.dsh.ui.download.FileDownloader.clearPendingTask();
        AppLifecycle.destroy(handler);
        if (androidBridge != null) {
            androidBridge.setActivity(null);
        }
        if (rootLayout != null) {
            rootLayout.removeAllViews();
        }
        if (webViewHost != null) {
            WebView wv = webViewHost.getWebView();
            if (wv != null) {
                try {
                    wv.stopLoading();
                    wv.setWebChromeClient(null);
                    wv.setWebViewClient(null);
                    wv.setDownloadListener(null);
                    wv.destroy();
                } catch (Exception e) {
                    Log.w(TAG, "error destroying webView", e);
                }
            }
        }
        if (pendingPermissionRequest != null) {
            try {
                pendingPermissionRequest.deny();
            } catch (Throwable ignored) {}
            pendingPermissionRequest = null;
        }
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        AppLifecycle.trimMemory(level, handler, webViewHost);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshTheme();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        pausedAtMs = System.currentTimeMillis();
        handler.removeCallbacks(pollServer);
        if (webViewHost != null) {
            AppLifecycle.pause(webViewHost.getWebView());
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        activeActivity = this;
        if (pendingWebViewRecovery) {
            pendingWebViewRecovery = false;
            recreateWebViewAndReload();
        }
        if (webViewHost != null) {
            AppLifecycle.resume(webViewHost.getWebView());
        }
        long backgroundMs = pausedAtMs > 0L ? (System.currentTimeMillis() - pausedAtMs) : 0L;
        pausedAtMs = 0L;
        if (backgroundMs >= 5_000L && appLoaded && CoreRuntimeState.serverUrl != null && !CoreRuntimeState.restarting) {
            CoreServiceLauncher.checkHealth(this);
        }
        refreshTheme();
        handler.removeCallbacks(pollServer);
        handler.post(pollServer);
    }

    private void refreshTheme() {
        ThemeRefresher.refresh(this, themeManager, rootLayout, splash, webViewHost);
        if (webViewHost != null && webViewHost.getWebView() != null) {
            String resolved = themeManager != null ? themeManager.getTheme() : "light";
            webViewHost.getWebView().evaluateJavascript(
                    "window.__AG_RESOLVED_THEME__='" + resolved + "'; window.__agOnSystemThemeChanged && window.__agOnSystemThemeChanged();", null);
        }
    }

    @Override
    public void onBackPressed() {
        if (!BackNavigator.handle(webViewHost != null ? webViewHost.getWebView() : null)) {
            super.onBackPressed();
        }
    }

    private void requestAppPermissions() {
        requestStoragePermissions();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            List<String> needed = new ArrayList<>();
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(android.Manifest.permission.RECORD_AUDIO);
            }
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add("android.permission.POST_NOTIFICATIONS");
            }
            if (!needed.isEmpty()) {
                requestPermissions(needed.toArray(new String[0]), REQUEST_MEDIA_PERMISSIONS);
            }
        }
    }

    private void requestStoragePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (!android.os.Environment.isExternalStorageManager()) {
                    android.content.SharedPreferences prefs = getSharedPreferences("dsh_prefs", MODE_PRIVATE);
                    if (prefs.getBoolean("storage_prompted", false)) {
                        return;
                    }
                    prefs.edit().putBoolean("storage_prompted", true).apply();
                    Intent intent = new Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                }
            } catch (Exception e) {
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQUEST_STORAGE);
            }
        }
    }

    @Override
    public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                      WebChromeClient.FileChooserParams fileChooserParams) {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        this.filePathCallback = callback;

        Intent chooserIntent = null;

        // 1. Try standard intent built by Chromium WebChromeClient
        if (fileChooserParams != null) {
            try {
                Intent defaultIntent = fileChooserParams.createIntent();
                if (defaultIntent != null) {
                    chooserIntent = Intent.createChooser(defaultIntent, "Select Media / Files");
                }
            } catch (Throwable t) {
                Log.w(TAG, "fileChooserParams.createIntent failed: " + t.getMessage());
            }
        }

        // 2. Fallback to universal ACTION_GET_CONTENT chooser (supports Gallery, Photos, Files)
        if (chooserIntent == null) {
            Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
            contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
            contentIntent.setType("*/*");
            if (fileChooserParams != null) {
                String[] acceptTypes = fileChooserParams.getAcceptTypes();
                if (acceptTypes != null && acceptTypes.length > 0) {
                    List<String> validMimes = new ArrayList<>();
                    for (String type : acceptTypes) {
                        if (type != null && type.contains("/")) {
                            validMimes.add(type.trim());
                        }
                    }
                    if (!validMimes.isEmpty()) {
                        contentIntent.putExtra(Intent.EXTRA_MIME_TYPES, validMimes.toArray(new String[0]));
                    }
                }
                if (fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    contentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
            }
            chooserIntent = Intent.createChooser(contentIntent, "Select Media / Files");
        }

        try {
            startActivityForResult(chooserIntent, REQUEST_FILE_CHOOSER);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Chooser failed, fallback to plain GET_CONTENT: " + e.getMessage());
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                if (fileChooserParams != null
                        && fileChooserParams.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                    fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                startActivityForResult(fallback, REQUEST_FILE_CHOOSER);
                return true;
            } catch (Throwable ex) {
                Log.e(TAG, "Cannot launch file chooser: " + ex.getMessage());
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                return false;
            }
        }
    }

    public static final int REQUEST_DIR_CHOOSER = 2002;

    public void launchDirectoryPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQUEST_DIR_CHOOSER);
        } catch (Throwable t) {
            Log.w(TAG, "Cannot launch directory picker: " + t.getMessage());
            if (webViewHost != null && webViewHost.getWebView() != null) {
                webViewHost.getWebView().evaluateJavascript("window.__onDirectoryPicked && window.__onDirectoryPicked(null);", null);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_DIR_CHOOSER) {
            String realPath = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                try {
                    grantUriPermission(getPackageName(), treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                try {
                    getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
                realPath = com.dsh.util.DocumentsContractHelper.resolveTreeUriToPath(this, treeUri);
            }
            if (webViewHost != null && webViewHost.getWebView() != null) {
                final String path = realPath;
                webViewHost.getWebView().post(new Runnable() {
                    @Override
                    public void run() {
                        String jsArg = path != null ? org.json.JSONObject.quote(path) : "null";
                        webViewHost.getWebView().evaluateJavascript(
                                "window.__onDirectoryPicked && window.__onDirectoryPicked(" + jsArg + ");", null);
                    }
                });
            }
            return;
        }
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] results = null;
                try {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                } catch (Throwable t) {
                    Log.w(TAG, "parseResult error: " + t.getMessage());
                }
                if (results == null && resultCode == RESULT_OK && data != null) {
                    ClipData clipData = data.getClipData();
                    if (clipData != null && clipData.getItemCount() > 0) {
                        results = new Uri[clipData.getItemCount()];
                        for (int i = 0; i < clipData.getItemCount(); i++) {
                            results[i] = clipData.getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (data.getDataString() != null) {
                        results = new Uri[]{Uri.parse(data.getDataString())};
                    }
                }
                if (results != null) {
                    for (Uri uri : results) {
                        if (uri != null) {
                            try {
                                grantUriPermission(getPackageName(), uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                            try {
                                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
        }
    }

    public void requestMediaPermissions(android.webkit.PermissionRequest request, List<String> permissions) {
        if (this.pendingPermissionRequest != null && this.pendingPermissionRequest != request) {
            try {
                this.pendingPermissionRequest.deny();
            } catch (Throwable ignored) {}
        }
        this.pendingPermissionRequest = request;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && permissions != null && !permissions.isEmpty()) {
            requestPermissions(permissions.toArray(new String[0]), REQUEST_MEDIA_PERMISSIONS);
        } else {
            if (request != null) {
                try {
                    request.grant(request.getResources());
                } catch (Throwable t) {
                    Log.w(TAG, "Failed granting media permissions: " + t.getMessage());
                }
            }
            this.pendingPermissionRequest = null;
        }
    }

    public void onMediaPermissionCanceled(android.webkit.PermissionRequest request) {
        if (this.pendingPermissionRequest != null && this.pendingPermissionRequest == request) {
            this.pendingPermissionRequest = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MEDIA_PERMISSIONS) {
            if (pendingPermissionRequest != null) {
                boolean allGranted = true;
                if (grantResults != null && grantResults.length > 0) {
                    for (int res : grantResults) {
                        if (res != PackageManager.PERMISSION_GRANTED) {
                            allGranted = false;
                            break;
                        }
                    }
                } else {
                    allGranted = false;
                }
                if (allGranted) {
                    try {
                        pendingPermissionRequest.grant(pendingPermissionRequest.getResources());
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed granting media permissions: " + t.getMessage());
                    }
                } else {
                    try {
                        pendingPermissionRequest.deny();
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed denying media permissions: " + t.getMessage());
                    }
                }
                pendingPermissionRequest = null;
            }
            return;
        }
        if (requestCode == com.dsh.ui.download.FileDownloader.REQUEST_STORAGE_DOWNLOAD) {
            WebView wv = (webViewHost != null) ? webViewHost.getWebView() : null;
            com.dsh.ui.download.FileDownloader.onPermissionResult(this, wv, requestCode, grantResults);
        }
    }
}
