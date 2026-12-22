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
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

/** The board itself: the same page as the desktop app, shown full-screen. */
public class MainActivity extends Activity {
    private WebView web;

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

        /** Looks at the repository's latest GitHub release and tells the page if it's newer than this app. */
        @JavascriptInterface
        public void checkUpdate() {
            final String repo = BuildConfig.GH_REPO;
            if (repo == null || repo.isEmpty()) return;
            new Thread(() -> {
                try {
                    Http.Result r = Http.request("GET", "https://api.github.com/repos/" + repo + "/releases/latest", null);
                    if (r.status != 200) return;
                    JSONObject rel = new JSONObject(r.body);
                    String tag = rel.optString("tag_name", "");
                    int latest = Integer.parseInt(tag.replaceAll(".*\\.", "").replaceAll("[^0-9]", "").isEmpty() ? "0" : tag.replaceAll(".*\\.", "").replaceAll("[^0-9]", ""));
                    if (latest <= BuildConfig.VERSION_CODE) return;
                    org.json.JSONArray assets = rel.optJSONArray("assets");
                    String apk = rel.optString("html_url", "");
                    if (assets != null) for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if (a.optString("name").endsWith(".apk")) apk = a.optString("browser_download_url", apk);
                    }
                    JSONObject info = new JSONObject();
                    info.put("version", tag.replaceFirst("^v", ""));
                    info.put("url", apk);
                    js("window.__updateAvailable&&window.__updateAvailable(" + info + ")");
                } catch (Exception ignored) { }
            }).start();
        }

        @JavascriptInterface
        public void http(final String id, final String method, final String url, final String body) {
            new Thread(() -> {
                Http.Result r = Http.request(method, url, body == null || body.isEmpty() ? null : body);
                js("window.__nativeHttpDone(" + JSONObject.quote(id) + "," + r.status + "," + JSONObject.quote(r.body) + ")");
            }).start();
        }
    }
}
