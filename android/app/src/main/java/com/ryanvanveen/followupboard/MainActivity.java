package com.ryanvanveen.followupboard;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;

/** The board itself: the same page as the desktop app, shown full-screen. */
public class MainActivity extends Activity {
    private WebView web;
    private String pendingUpdate; // waiting for "Install unknown apps" to be allowed (main thread only)
    private boolean downloading;  // main thread only

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(isDark() ? R.style.AppThemeDark : R.style.AppTheme);
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        setContentView(web);
        applyTheme();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                applyFilterFromIntent(getIntent());
            }
        });
        web.loadUrl("file:///android_asset/index.html");

        CheckWorker.ensureChannel(this);
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        Alarms.scheduleAll(this);
    }

    private boolean systemDark() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private boolean isDark() {
        String t = Prefs.theme(this);
        return "dark".equals(t) || ("auto".equals(t) && systemDark());
    }

    /** Colours everything around the page (status bar, background, dropdowns) to match the board. */
    private void applyTheme() {
        boolean dark = isDark();
        int style = dark ? R.style.AppThemeDark : R.style.AppTheme;
        int bg = getColor(dark ? R.color.bg_dark : R.color.bg);
        setTheme(style);
        web.setBackgroundColor(bg);
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(bg));
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(bg);
        View d = w.getDecorView();
        int flags = d.getSystemUiVisibility();
        d.setSystemUiVisibility(dark ? flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR : flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        if (Build.VERSION.SDK_INT >= 31) getSplashScreen().setSplashScreenTheme(style); // next start opens in the same colour
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        applyTheme();
        js("window.__deviceThemeChanged&&window.__deviceThemeChanged()");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyFilterFromIntent(intent);
    }

    /** Opening from a notification shows what's due. */
    private void applyFilterFromIntent(Intent i) {
        if (i != null && i.getStringExtra("filter") != null) {
            web.evaluateJavascript("window.fubSync&&fubSync.pull()", null);
            i.removeExtra("filter");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.fubSync&&fubSync.pull()", null);
        if (pendingUpdate != null) { // back from the "Install unknown apps" screen
            String url = pendingUpdate;
            pendingUpdate = null;
            if (getPackageManager().canRequestPackageInstalls()) downloadAndInstall(url);
            else report("blocked", "");
        }
    }

    /** Tells the page how the update is going. */
    private void report(String state, String detail) {
        js("window.__updateStatus&&window.__updateStatus(" + JSONObject.quote(state) + "," + JSONObject.quote(detail) + ")");
    }

    private void startUpdate(String url) {
        if (downloading) return;
        if (url == null || !url.startsWith("https://github.com/" + BuildConfig.GH_REPO + "/releases/download/")) {
            report("error", "not an update address");
            return;
        }
        if (getPackageManager().canRequestPackageInstalls()) { downloadAndInstall(url); return; }
        // Android asks once whether this app may install updates.
        pendingUpdate = url;
        report("permission", "");
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            pendingUpdate = null;
            report("error", "couldn't open the permission screen");
        }
    }

    private void downloadAndInstall(String url) {
        downloading = true;
        report("progress", "0");
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "updates");
                dir.mkdirs();
                File apk = new File(dir, "Follow-Up-Board.apk");
                Http.download(url, apk, pct -> report("progress", String.valueOf(pct)));
                report("installing", "");
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".updates", apk);
                Intent install = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                runOnUiThread(() -> {
                    try { startActivity(install); }
                    catch (ActivityNotFoundException e) { report("error", "couldn't open the installer"); }
                });
            } catch (java.net.UnknownHostException e) {
                report("error", "no connection");
            } catch (Exception e) {
                report("error", e.getMessage() == null ? "download failed" : e.getMessage());
            } finally {
                runOnUiThread(() -> downloading = false);
            }
        }).start();
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__back&&window.__back()", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    private void js(String code) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    /** Methods the page can call. */
    private class Bridge {
        @JavascriptInterface
        public String getConfig() { return Prefs.toJson(MainActivity.this); }

        @JavascriptInterface
        public void saveConfig(String json) {
            Prefs.saveConn(MainActivity.this, json);
            Alarms.scheduleAll(MainActivity.this);
        }

        @JavascriptInterface
        public void saveNotify(String json) {
            Prefs.saveNotify(MainActivity.this, json);
            Alarms.scheduleAll(MainActivity.this);
        }

        @JavascriptInterface
        public boolean systemDark() { return MainActivity.this.systemDark(); }

        @JavascriptInterface
        public void setTheme(String choice) {
            Prefs.saveTheme(MainActivity.this, choice);
            runOnUiThread(MainActivity.this::applyTheme);
        }

        @JavascriptInterface
        public void testNotification() {
            CheckWorker.enqueue(MainActivity.this, CheckWorker.TEST);
        }

        @JavascriptInterface
        public void copyText(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Follow-ups", text));
        }

        @JavascriptInterface
        public void openUrl(String url) {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (ActivityNotFoundException ignored) { }
        }

        /** Downloads a new version from this app's GitHub releases and opens Android's installer. */
        @JavascriptInterface
        public void installUpdate(String url) { runOnUiThread(() -> startUpdate(url)); }

        @JavascriptInterface
        public void http(final String id, final String method, final String url, final String body) {
            new Thread(() -> {
                Http.Result r = Http.request(method, url, body == null || body.isEmpty() ? null : body);
                js("window.__nativeHttpDone(" + JSONObject.quote(id) + "," + r.status + "," + JSONObject.quote(r.body) + ")");
            }).start();
        }
    }
}
