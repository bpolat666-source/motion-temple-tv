package com.motiontemple.tv;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.webkit.WebViewAssetLoader;

import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_CAMERA = 101;

    private WebView webView;
    private LinearLayout camCard;
    private TextView statusText;
    private NativeCameraTracker tracker;
    private volatile boolean pageLoaded = false, fallback = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        webView = new WebView(this);
        root.addView(webView, new FrameLayout.LayoutParams(-1, -1));

        // Kamera karti (4:3, sag ust)
        TextureView texture = new TextureView(this);
        CameraOverlayView overlay = new CameraOverlayView(this);
        FrameLayout preview = new FrameLayout(this);
        preview.addView(texture, new FrameLayout.LayoutParams(-1, -1));
        preview.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        statusText = new TextView(this);
        statusText.setGravity(Gravity.CENTER);
        statusText.setTextSize(11f);
        statusText.setTextColor(Color.WHITE);
        statusText.setText("Kamera açılıyor...");

        camCard = new LinearLayout(this);
        camCard.setOrientation(LinearLayout.VERTICAL);
        camCard.setBackgroundColor(Color.parseColor("#080e1c"));
        camCard.addView(preview, new LinearLayout.LayoutParams(-1, dp(186)));
        camCard.addView(statusText, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(248), -2, Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(16), dp(20), 0);
        root.addView(camCard, lp);
        setContentView(root);

        configureWebView();
        tracker = new NativeCameraTracker(this, texture, overlay, new NativeCameraTracker.Listener() {
            @Override
            public void onMotionUpdate(int lane, float x, float y, boolean jump, boolean slide, int pixels, int fps) {
                js(String.format(Locale.US,
                        "window.onNativeMotion && window.onNativeMotion(%d,%.3f,%.3f,%b,%b,%d,%d)",
                        lane, x, y, jump, slide, pixels, fps));
            }

            @Override
            public void onStatusChanged(String text, int level) {
                runOnUiThread(() -> {
                    statusText.setText(text);
                    statusText.setBackgroundColor(Color.parseColor(level == 0 ? "#14532d" : "#78350f"));
                });
            }

            @Override
            public void onFallbackRequired(String reason) {
                runOnUiThread(() -> useWebCamera(reason));
            }
        });

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html");
        if (!hasCamera()) requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
    }

    private void js(String code) {
        runOnUiThread(() -> {
            if (webView != null && pageLoaded) webView.evaluateJavascript(code, null);
        });
    }

    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                pageLoaded = true;
                if (fallback) js("window.enableWebCameraFallback && window.enableWebCameraFallback('Native kamera kapalı')");
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });
    }

    private void useWebCamera(String reason) {
        if (fallback) return;
        fallback = true;
        camCard.setVisibility(View.GONE);
        String safe = reason == null ? "" : reason.replace("'", "").replace("\n", " ");
        js("window.enableWebCameraFallback && window.enableWebCameraFallback('" + safe + "')");
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void setCameraConfig(int sensIdx, boolean mirror) {
            runOnUiThread(() -> tracker.setConfig(sensIdx, mirror));
        }

        @JavascriptInterface
        public void setGameLane(int lane) {
            // Serit artik vucut konumundan geliyor
        }
    }

    private boolean hasCamera() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code != REQ_CAMERA) return;
        if (hasCamera()) tracker.start();
        else useWebCamera("Kamera izni yok");
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            String key = null;
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT: key = "LEFT"; break;
                case KeyEvent.KEYCODE_DPAD_RIGHT: key = "RIGHT"; break;
                case KeyEvent.KEYCODE_DPAD_UP: key = "UP"; break;
                case KeyEvent.KEYCODE_DPAD_DOWN: key = "DOWN"; break;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    // OK tusunu basili tut: yeniden ayarla
                    if (event.getRepeatCount() == 15) tracker.recalibrate();
                    if (event.getRepeatCount() > 0) return true;
                    key = "OK";
                    break;
            }
            if (key != null) {
                js("window.tvInput && window.tvInput('" + key + "')");
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onResume() {
        super.onResume();
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        webView.onResume();
        if (!fallback && hasCamera()) tracker.start();
    }

    @Override
    protected void onPause() {
        tracker.stop();
        webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        tracker.release();
        webView.destroy();
        webView = null;
        super.onDestroy();
    }
}
