package com.motiontemple.tv;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final int REQ_CAMERA = 101;

    private WebView webView;
    private LinearLayout nativeCamCard;
    private TextureView camTextureView;
    private CameraOverlayView camOverlayView;
    private TextView camStatusText;

    private NativeCameraTracker nativeTracker;
    private boolean pageLoaded = false;
    private boolean usingFallbackWebCam = false;
    private final AtomicBoolean jsBusy = new AtomicBoolean(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#070b14"));

        // 1. Fullscreen Game WebView
        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
        root.addView(webView);

        // 2. Native Low-Latency Camera Preview Card (Top-Right)
        nativeCamCard = buildNativeCamCard();
        root.addView(nativeCamCard);

        setContentView(root);
        configureWebView();

        nativeTracker = new NativeCameraTracker(this, camTextureView, camOverlayView, new NativeCameraTracker.Listener() {
            @Override
            public void onMotionUpdate(int lane, float x, float y, boolean jump, boolean slide, int activePixels, int fps) {
                if (!pageLoaded || usingFallbackWebCam) return;
                if (!jump && !slide && !jsBusy.compareAndSet(false, true)) return;

                final String js = String.format(
                        Locale.US,
                        "window.onNativeMotion && window.onNativeMotion(%d, %.3f, %.3f, %s, %s, %d, %d)",
                        lane, x, y, jump ? "true" : "false", slide ? "true" : "false", activePixels, fps
                );
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(js, value -> jsBusy.set(false));
                    } else {
                        jsBusy.set(false);
                    }
                });
            }

            @Override
            public void onStatusChanged(String statusText, int level) {
                runOnUiThread(() -> {
                    if (camStatusText == null) return;
                    camStatusText.setText(statusText);
                    if (level == 2) {
                        camStatusText.setBackgroundColor(Color.parseColor("#7f1d1d"));
                        camStatusText.setTextColor(Color.parseColor("#fee2e2"));
                    } else if (level == 1) {
                        camStatusText.setBackgroundColor(Color.parseColor("#78350f"));
                        camStatusText.setTextColor(Color.parseColor("#fef3c7"));
                    } else {
                        camStatusText.setBackgroundColor(Color.parseColor("#14532d"));
                        camStatusText.setTextColor(Color.parseColor("#dcfce7"));
                    }
                });
            }

            @Override
            public void onFallbackRequired(String reason) {
                runOnUiThread(() -> switchToWebCameraFallback(reason));
            }
        });

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } else {
            bootApp();
        }
    }

    private LinearLayout buildNativeCamCard() {
        int cardW = dp(248);
        int previewH = dp(154);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);

        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.argb(225, 8, 14, 28));
        border.setStroke(dp(2), Color.parseColor("#22c55e"));
        border.setCornerRadius(dp(10));
        card.setBackground(border);
        card.setPadding(dp(2), dp(2), dp(2), dp(2));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.TOP | Gravity.END;
        cardLp.setMargins(0, dp(16), dp(20), 0);
        card.setLayoutParams(cardLp);

        FrameLayout previewWrap = new FrameLayout(this);
        previewWrap.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                previewH
        ));
        previewWrap.setBackgroundColor(Color.parseColor("#0f172a"));

        camTextureView = new TextureView(this);
        camTextureView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
        previewWrap.addView(camTextureView);

        camOverlayView = new CameraOverlayView(this);
        camOverlayView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
        previewWrap.addView(camOverlayView);

        camStatusText = new TextView(this);
        camStatusText.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        ));
        camStatusText.setGravity(Gravity.CENTER);
        camStatusText.setPadding(dp(6), dp(5), dp(6), dp(5));
        camStatusText.setTextSize(11f);
        camStatusText.setTypeface(null, Typeface.BOLD);
        camStatusText.setBackgroundColor(Color.parseColor("#78350f"));
        camStatusText.setTextColor(Color.parseColor("#fef3c7"));
        camStatusText.setText("NATIVE KAMERA BAŞLATILIYOR...");

        card.addView(previewWrap);
        card.addView(camStatusText);
        return card;
    }

    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageLoaded = true;
                if (usingFallbackWebCam) {
                    webView.evaluateJavascript("window.enableWebCameraFallback && window.enableWebCameraFallback('Native kamera kapalı')", null);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });
    }

    private void bootApp() {
        if (!pageLoaded) {
            webView.loadUrl("https://appassets.androidplatform.net/assets/index.html");
        }
        if (!usingFallbackWebCam && nativeTracker != null) {
            nativeTracker.start();
        }
    }

    private void switchToWebCameraFallback(String reason) {
        if (usingFallbackWebCam) return;
        usingFallbackWebCam = true;
        nativeCamCard.setVisibility(View.GONE);
        String safeReason = reason == null ? "" : reason.replace("'", "");
        if (webView != null) {
            webView.evaluateJavascript(
                    "window.enableWebCameraFallback && window.enableWebCameraFallback('" + safeReason + "')",
                    null
            );
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void setCameraConfig(int sensIdx, boolean mirror) {
            if (nativeTracker != null) {
                nativeTracker.setConfig(sensIdx, mirror);
            }
        }

        @JavascriptInterface
        public void setGameLane(int lane) {
            if (nativeTracker != null) {
                nativeTracker.setExternalLane(lane);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            bootApp();
        }
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && webView != null) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                webView.evaluateJavascript("window.tvInput && window.tvInput('LEFT')", null);
                return true;
            } else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                webView.evaluateJavascript("window.tvInput && window.tvInput('RIGHT')", null);
                return true;
            } else if (code == KeyEvent.KEYCODE_DPAD_UP) {
                webView.evaluateJavascript("window.tvInput && window.tvInput('UP')", null);
                return true;
            } else if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                webView.evaluateJavascript("window.tvInput && window.tvInput('DOWN')", null);
                return true;
            } else if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                webView.evaluateJavascript("window.tvInput && window.tvInput('OK')", null);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
        if (webView != null) webView.onResume();
        if (!usingFallbackWebCam && nativeTracker != null &&
                checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            nativeTracker.start();
        }
    }

    @Override
    protected void onPause() {
        if (nativeTracker != null) nativeTracker.stop();
        if (webView != null) webView.onPause();
        super.onPause();
    }
}
