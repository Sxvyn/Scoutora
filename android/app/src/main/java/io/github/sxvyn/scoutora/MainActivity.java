package io.github.sxvyn.scoutora;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.widget.Toast;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Scoutora for Android: shows the live Scoutora web app full screen, with camera and photo support. */
public class MainActivity extends ComponentActivity {
    private static final String HOME = "https://sxvyn.github.io/Scoutora/";
    private static final String HOST = "sxvyn.github.io";
    private static final int REQ_CAMERA = 1, REQ_FILE = 2;

    private WebView web;
    private volatile boolean pageReady = false;
    private String pendingCred = null;
    private PermissionRequest pendingPermission;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraPhotoUri;
    private volatile String pageHost = "";

    /** Lets the Scoutora web page start/stop the Marketplace overlay (only when the page is Scoutora itself). */
    class Bridge {
        @JavascriptInterface public boolean overlayRunning() { return OverlayService.running; }
        @JavascriptInterface public boolean alertsRunning() { return AlertService.running; }
        @JavascriptInterface public void openBrowser(String url) {
            if (!HOST.equalsIgnoreCase(pageHost) || url == null || !url.startsWith("https://")) return;
            runOnUiThread(() -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (ActivityNotFoundException ignored) { } });
        }
        @JavascriptInterface public void startAlerts(String topic) {
            if (!HOST.equalsIgnoreCase(pageHost) || topic == null || !topic.matches("[A-Za-z0-9_-]{8,64}")) return;
            runOnUiThread(() -> {
                if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 77);
                AlertService.start(MainActivity.this, topic);
            });
        }
        @JavascriptInterface public void stopAlerts() { if (HOST.equalsIgnoreCase(pageHost)) AlertService.stop(MainActivity.this); }
        @JavascriptInterface public void stopOverlay() { if (HOST.equalsIgnoreCase(pageHost)) stopService(new Intent(MainActivity.this, OverlayService.class)); }
        @JavascriptInterface public void startOverlay(String json) {
            if (!HOST.equalsIgnoreCase(pageHost) || json == null || json.length() > 3_000_000) return;
            try (FileOutputStream out = new FileOutputStream(new File(getFilesDir(), "overlay.json"))) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) { return; }
            runOnUiThread(() -> {
                if (!Settings.canDrawOverlays(MainActivity.this)) {
                    Toast.makeText(MainActivity.this, "Turn on \"Allow display over other apps\" for Scoutora, then come back and tap Start again.", Toast.LENGTH_LONG).show();
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                    return;
                }
                if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 3);
                if (OverlayService.running) stopService(new Intent(MainActivity.this, OverlayService.class));
                startActivity(new Intent(MainActivity.this, CaptureActivity.class));
            });
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0a0910"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        long vc = 0; try { vc = android.os.Build.VERSION.SDK_INT >= 28 ? getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode() : getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception ignored) { }
        s.setUserAgentString(s.getUserAgentString() + " ScoutoraApp/1.1 build/" + vc);

        web.addJavascriptInterface(new Bridge(), "ScoutoraAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                pageHost = Uri.parse(url).getHost() == null ? "" : Uri.parse(url).getHost();
            }
            @Override
            public void onPageFinished(WebView view, String url) { pageReady = true; deliverSignin(); }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equalsIgnoreCase(u.getHost())) return false;   // stay inside the app
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                return true;                                            // eBay, maps, store links open in their own apps
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    boolean wantsCamera = false;
                    for (String r : request.getResources())
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCamera = true;
                    if (!wantsCamera || !HOST.equalsIgnoreCase(request.getOrigin().getHost())) { request.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        pendingPermission = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                String[] types = params.getAcceptTypes();
                boolean images = types.length == 0 || types[0].isEmpty() || types[0].startsWith("image");
                pick.setType(images ? "image/*" : "*/*");
                Intent chooser = Intent.createChooser(pick, "Choose");
                cameraPhotoUri = null;
                if (images && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    try {
                        File dir = new File(getCacheDir(), "photos");
                        dir.mkdirs();
                        File f = File.createTempFile("scan_", ".jpg", dir);
                        cameraPhotoUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                        Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                        cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraPhotoUri);
                        cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        if (params.isCaptureEnabled()) chooser = cam;
                        else chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{cam});
                    } catch (Exception ignored) { cameraPhotoUri = null; }
                } else if (images && params.isCaptureEnabled()) {
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                }
                try { startActivityForResult(chooser, REQ_FILE); }
                catch (ActivityNotFoundException e) { fileCallback.onReceiveValue(null); fileCallback = null; return false; }
                return true;
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                // Let the web app go back a screen (or close a popup); leave the app if it's already on a main tab.
                web.evaluateJavascript("(function(){var s=document.querySelectorAll('.sheet');if(s.length){s[s.length-1].remove();return 1}var b=document.querySelector('[data-a=back]');if(b){b.click();return 1}return 0})()",
                        v -> { if (!"1".equals(v)) moveTaskToBack(true); });
            }
        });

        if (state != null) web.restoreState(state);
        else web.loadUrl(HOME);
        takeSignin(getIntent());
    }

    // Google sign-in happens in the phone's browser (Google blocks it inside apps), then comes back as scoutora://signin#cred=...
    @Override
    protected void onNewIntent(Intent intent) { super.onNewIntent(intent); setIntent(intent); takeSignin(intent); }

    private void takeSignin(Intent intent) {
        Uri d = intent == null ? null : intent.getData();
        if (d == null || !"scoutora".equals(d.getScheme())) return;
        String frag = d.getEncodedFragment() == null ? "" : d.getEncodedFragment();
        for (String part : frag.split("&")) if (part.startsWith("cred=")) pendingCred = part.substring(5);
        if (pendingCred != null && !pendingCred.matches("[A-Za-z0-9._-]{20,5000}")) pendingCred = null;
        deliverSignin();
    }

    private void deliverSignin() {
        if (pendingCred == null || !pageReady || web == null) return;
        String c = pendingCred; pendingCred = null;
        web.evaluateJavascript("window.scoutoraSignin&&scoutoraSignin('" + c + "')", null);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); web.saveState(out); }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_CAMERA && pendingPermission != null) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED)
                pendingPermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingPermission.deny();
            pendingPermission = null;
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_FILE || fileCallback == null) return;
        Uri[] value = null;
        if (result == Activity.RESULT_OK) {
            if (data != null && data.getData() != null) value = new Uri[]{data.getData()};
            else if (cameraPhotoUri != null) value = new Uri[]{cameraPhotoUri};
        }
        fileCallback.onReceiveValue(value);
        fileCallback = null;
    }
}
