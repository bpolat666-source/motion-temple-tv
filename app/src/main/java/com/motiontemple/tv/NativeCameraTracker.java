package com.motiontemple.tv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.PointF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.pose.Pose;
import com.google.mlkit.vision.pose.PoseDetection;
import com.google.mlkit.vision.pose.PoseDetector;
import com.google.mlkit.vision.pose.PoseLandmark;
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions;

import java.util.Arrays;
import java.util.concurrent.Executor;

public class NativeCameraTracker {
    public interface Listener {
        void onMotionUpdate(int lane, float x, float y, boolean jump, boolean slide, int activePixels, int fps);
        void onStatusChanged(String statusText, int level); // 0=ok, 1=uyari, 2=hata
        void onFallbackRequired(String reason);
    }

    // Tam sag/sol icin gereken kayma (omuz genisligi cinsinden). Kucuk = hassas
    private static final float[] RANGE = {1.6f, 1.2f, 0.9f, 0.65f};
    private static final float JUMP = 0.30f;   // omuz genisligi kadar yukari
    private static final float SQUAT = -0.55f; // asagi
    private static final int CALIB_FRAMES = 20;

    private final Context context;
    private final TextureView textureView;
    private final CameraOverlayView overlay;
    private final Listener listener;
    private final HandlerThread thread = new HandlerThread("PoseTracker");
    private final Handler bg;
    private final Executor bgExec;
    private final PoseDetector detector = PoseDetection.getClient(
            new PoseDetectorOptions.Builder().setDetectorMode(PoseDetectorOptions.STREAM_MODE).build());

    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader imageReader, busyReader;
    private Surface previewSurface;
    private int rotation = 0;

    private volatile boolean running = false, mirror = true, recalibrate = true;
    private volatile int sensIdx = 1, gen = 0;

    private final OneEuro fx = new OneEuro(), fy = new OneEuro();
    private int calibCount = 0, lane = 1, frames = 0, fps = 0;
    private float x0, y0, s0, sumX, sumY, sumS, lastJoy;
    private boolean calibrated, jumpArmed = true, squatArmed = true;
    private long lastSeen, fpsStart, lastFrame;

    public NativeCameraTracker(Context context, TextureView textureView, CameraOverlayView overlay, Listener listener) {
        this.context = context;
        this.textureView = textureView;
        this.overlay = overlay;
        this.listener = listener;
        thread.start();
        bg = new Handler(thread.getLooper());
        bgExec = bg::post;
    }

    public void setConfig(int newSens, boolean newMirror) {
        sensIdx = Math.max(0, Math.min(RANGE.length - 1, newSens));
        if (mirror != newMirror) recalibrate = true;
        mirror = newMirror;
        textureView.post(() -> textureView.setScaleX(mirror ? -1f : 1f));
    }

    public void recalibrate() { recalibrate = true; }

    public void start() {
        if (running) return;
        running = true;
        recalibrate = true;
        final int g = ++gen;
        textureView.setScaleX(mirror ? -1f : 1f);
        if (textureView.isAvailable()) {
            bg.post(() -> open(g, textureView.getSurfaceTexture()));
        }
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                if (running) { final int now = gen; bg.post(() -> open(now, s)); }
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture s) {}
        });
    }

    public void stop() {
        running = false;
        gen++;
        bg.post(this::closeCamera);
    }

    public void release() {
        stop();
        bg.post(() -> { detector.close(); thread.quitSafely(); });
    }

    private void closeCamera() {
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (imageReader != null && imageReader != busyReader) imageReader.close();
        imageReader = null;
        if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
    }

    private void fail(String reason) {
        if (!running) return;
        stop();
        listener.onFallbackRequired(reason);
    }

    @SuppressLint("MissingPermission")
    private void open(int g, SurfaceTexture texture) {
        if (g != gen || camera != null || texture == null) return;
        try {
            CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            String[] ids = manager.getCameraIdList();
            if (ids.length == 0) { fail("Kamera bulunamadı"); return; }
            String id = ids[0];
            for (String c : ids) {
                Integer f = manager.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
                if (f != null && f != CameraCharacteristics.LENS_FACING_BACK) { id = c; break; }
            }
            CameraCharacteristics chars = manager.getCameraCharacteristics(id);
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            rotation = orientation == null ? 0 : orientation;
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = chooseSize(map.getOutputSizes(ImageFormat.YUV_420_888));
            texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
            previewSurface = new Surface(texture);

            imageReader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(this::onImage, bg);
            lastFrame = 0;

            manager.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice c) {
                    if (g != gen) { c.close(); return; }
                    camera = c;
                    startSession(g);
                }
                public void onDisconnected(CameraDevice c) { c.close(); fail("Kamera bağlantısı kesildi"); }
                public void onError(CameraDevice c, int e) { c.close(); fail("Kamera hata kodu " + e); }
            }, bg);

            bg.postDelayed(() -> { if (g == gen && lastFrame == 0) fail("Kameradan görüntü gelmiyor"); }, 5000);
        } catch (Exception e) {
            fail("Kamera açılamadı: " + e.getMessage());
        }
    }

    private void startSession(int g) {
        try {
            final CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(previewSurface);
            req.addTarget(imageReader.getSurface());
            camera.createCaptureSession(Arrays.asList(previewSurface, imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        public void onConfigured(CameraCaptureSession s) {
                            if (g != gen) return;
                            session = s;
                            try { s.setRepeatingRequest(req.build(), null, bg); }
                            catch (Exception e) { fail("Önizleme başlatılamadı"); }
                        }
                        public void onConfigureFailed(CameraCaptureSession s) { fail("Kamera oturumu başarısız"); }
                    }, bg);
        } catch (Exception e) {
            fail("Kamera oturumu hatası");
        }
    }

    private Size chooseSize(Size[] sizes) {
        Size best = sizes[0];
        int bestScore = Integer.MAX_VALUE;
        for (Size s : sizes) {
            int score = Math.abs(s.getWidth() - 640) + Math.abs(s.getHeight() - 480);
            if (score < bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    // Algilama mesgulse kare atilir, boylece gecikme birikmez
    private void onImage(ImageReader reader) {
        if (reader != imageReader) return;
        Image img = reader.acquireLatestImage();
        if (img == null) return;
        lastFrame = SystemClock.uptimeMillis();
        if (busyReader != null) { img.close(); return; }
        busyReader = reader;
        final int g = gen;
        final boolean sideways = rotation % 180 != 0;
        final float w = sideways ? img.getHeight() : img.getWidth();
        final float h = sideways ? img.getWidth() : img.getHeight();
        detector.process(InputImage.fromMediaImage(img, rotation))
                .addOnSuccessListener(bgExec, pose -> { if (g == gen) onPose(pose, w, h); })
                .addOnFailureListener(bgExec, e -> Log.e("PoseTracker", "Algilama hatasi", e))
                .addOnCompleteListener(bgExec, t -> {
                    img.close();
                    busyReader = null;
                    if (reader != imageReader) reader.close();
                });
    }

    private void onPose(Pose pose, float w, float h) {
        long now = SystemClock.uptimeMillis();
        frames++;
        if (now - fpsStart >= 1000) {
            fps = Math.round(frames * 1000f / (now - fpsStart));
            frames = 0;
            fpsStart = now;
            listener.onStatusChanged(fps + " FPS | " + (calibrated ? "HAZIR" : "AYARLANIYOR"), calibrated ? 0 : 1);
        }
        if (recalibrate) {
            recalibrate = false;
            calibrated = false;
            calibCount = 0;
        }

        PoseLandmark l = pose.getPoseLandmark(PoseLandmark.LEFT_SHOULDER);
        PoseLandmark r = pose.getPoseLandmark(PoseLandmark.RIGHT_SHOULDER);
        if (l == null || r == null || l.getInFrameLikelihood() < 0.6f || r.getInFrameLikelihood() < 0.6f) {
            if (now - lastSeen > 2000) recalibrate = true;
            overlay.update(null, null, 0, lane, "Omuzların görünsün");
            return;
        }
        lastSeen = now;

        PointF a = norm(l, w, h), b = norm(r, w, h);
        float cx = fx.filter((a.x + b.x) / 2, now);
        float cy = fy.filter((a.y + b.y) / 2, now);
        float width = (float) Math.hypot(a.x - b.x, (a.y - b.y) * h / w);
        if (width < 0.05f) return;

        if (!calibrated) {
            if (calibCount > 0 && Math.hypot(cx - sumX / calibCount, cy - sumY / calibCount) > width * 0.25f) calibCount = 0;
            if (calibCount == 0) sumX = sumY = sumS = 0;
            sumX += cx; sumY += cy; sumS += width;
            if (++calibCount >= CALIB_FRAMES) {
                x0 = sumX / calibCount; y0 = sumY / calibCount; s0 = sumS / calibCount;
                calibrated = true;
                lane = 1;
                lastJoy = 0;
                listener.onMotionUpdate(1, 0.5f, cy, false, false, 999, fps);
            }
            overlay.update(a, b, 0, 1, "Sabit dur: " + calibCount * 100 / CALIB_FRAMES + "%");
            return;
        }

        float joy = Math.max(-1f, Math.min(1f, (cx - x0) / (s0 * RANGE[sensIdx])));
        float up = (y0 - cy) * h / (s0 * w);

        int newLane = lane;
        if (joy < -0.5f) newLane = 0;
        else if (joy > 0.5f) newLane = 2;
        else if (Math.abs(joy) < 0.3f) newLane = 1;

        boolean jump = jumpArmed && up > JUMP;
        boolean slide = squatArmed && up < SQUAT;
        if (jump) { jumpArmed = false; overlay.showBadge("ZIPLA!", Color.rgb(14, 165, 233)); }
        else if (up < 0.12f) jumpArmed = true;
        if (slide) { squatArmed = false; overlay.showBadge("EĞİL!", Color.rgb(217, 119, 6)); }
        else if (up > -0.25f) squatArmed = true;

        // Dururken kameraya yaklasma/uzaklasmaya yavasca uy
        if (Math.abs(up) < 0.15f) {
            y0 += (cy - y0) * 0.01f;
            s0 += (width - s0) * 0.01f;
        }

        if (newLane != lane || jump || slide || Math.abs(joy - lastJoy) > 0.05f) {
            lane = newLane;
            lastJoy = joy;
            listener.onMotionUpdate(lane, (joy + 1) / 2, cy, jump, slide, 999, fps);
        }
        overlay.update(a, b, joy, lane, "");
    }

    private PointF norm(PoseLandmark p, float w, float h) {
        float x = p.getPosition().x / w;
        return new PointF(mirror ? 1 - x : x, p.getPosition().y / h);
    }

    // One Euro filtresi: dururken titremeyi keser, hizli harekette gecikmez
    private static class OneEuro {
        private float x, dx;
        private long t;

        float filter(float value, long now) {
            if (t == 0 || now - t > 500) { x = value; dx = 0; t = now; return x; }
            float dt = Math.max(1, now - t) / 1000f;
            t = now;
            dx += alpha(1f, dt) * ((value - x) / dt - dx);
            x += alpha(1.5f + 5f * Math.abs(dx), dt) * (value - x);
            return x;
        }

        private static float alpha(float cutoff, float dt) {
            return 1f / (1f + 1f / (float) (2 * Math.PI * cutoff * dt));
        }
    }
}
