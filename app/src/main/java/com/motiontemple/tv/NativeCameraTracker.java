package com.motiontemple.tv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.util.Arrays;

public class NativeCameraTracker {
    public interface Listener {
        void onMotionUpdate(int lane, float x, float y, boolean jump, boolean slide, int activePixels, int fps);
        void onStatusChanged(String statusText, int level); // 0=ok, 1=warn, 2=err
        void onFallbackRequired(String reason);
    }

    private static final int W = CameraOverlayView.GRID_W; // 48
    private static final int H = CameraOverlayView.GRID_H; // 36

    private static final int[] DIFF_THRESH = {26, 20, 15, 11};
    private static final int[] ZONE_MIN = {14, 10, 7, 5};
    private static final String[] SENS_NAMES = {"DÜŞÜK", "ORTA", "YÜKSEK", "ULTRA"};

    private final Context context;
    private final TextureView textureView;
    private final CameraOverlayView overlayView;
    private final Listener listener;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private Surface previewSurface;
    private Range<Integer> bestFpsRange;

    private volatile boolean running = false;
    private volatile boolean receivedAnyFrame = false;
    private volatile int sensIdx = 1;
    private volatile boolean mirror = true;
    private volatile int trackedLane = 1;

    private final int[] prevGray = new int[W * H];
    private final boolean[] activeMask = new boolean[W * H];
    private final int[] zoneScore = new int[9];
    private boolean hasPrev = false;

    private int candidateLane = 1;
    private int candidateStreak = 0;
    private long lastJumpMs = 0L;
    private long lastSlideMs = 0L;
    private int lastEmittedLane = -1;
    private int overlayTick = 0;

    private int frameCounter = 0;
    private int currentFps = 0;
    private long fpsWindowStart = 0L;

    public NativeCameraTracker(Context context, TextureView textureView, CameraOverlayView overlayView, Listener listener) {
        this.context = context;
        this.textureView = textureView;
        this.overlayView = overlayView;
        this.listener = listener;
    }

    public void setConfig(int newSensIdx, boolean newMirror) {
        if (newSensIdx < 0) newSensIdx = 0;
        if (newSensIdx >= SENS_NAMES.length) newSensIdx = SENS_NAMES.length - 1;
        this.sensIdx = newSensIdx;
        this.mirror = newMirror;
        textureView.post(() -> textureView.setScaleX(mirror ? -1f : 1f));
    }

    public void setExternalLane(int lane) {
        this.trackedLane = Math.max(0, Math.min(2, lane));
        this.candidateLane = this.trackedLane;
        this.candidateStreak = 0;
        this.lastEmittedLane = this.trackedLane;
        overlayView.setLane(this.trackedLane);
    }

    public void start() {
        if (running) return;
        running = true;
        receivedAnyFrame = false;
        hasPrev = false;
        candidateStreak = 0;
        lastEmittedLane = -1;
        frameCounter = 0;
        fpsWindowStart = SystemClock.uptimeMillis();

        bgThread = new HandlerThread("NativeCamTracker");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());

        textureView.post(() -> textureView.setScaleX(mirror ? -1f : 1f));

        if (textureView.isAvailable()) {
            openCameraInternal(textureView.getSurfaceTexture());
        } else {
            textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                    if (running) openCameraInternal(surface);
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
            });
        }

        bgHandler.postDelayed(() -> {
            if (running && !receivedAnyFrame) {
                triggerFallback("Native kamera kare zaman aşımı");
            }
        }, 4500L);
    }

    public void stop() {
        running = false;
        if (bgHandler != null) bgHandler.removeCallbacksAndMessages(null);
        try { if (captureSession != null) { captureSession.close(); captureSession = null; } } catch (Throwable ignored) {}
        try { if (cameraDevice != null) { cameraDevice.close(); cameraDevice = null; } } catch (Throwable ignored) {}
        try { if (imageReader != null) { imageReader.close(); imageReader = null; } } catch (Throwable ignored) {}
        try { if (previewSurface != null) { previewSurface.release(); previewSurface = null; } } catch (Throwable ignored) {}
        if (bgThread != null) { bgThread.quitSafely(); bgThread = null; bgHandler = null; }
    }

    private void triggerFallback(String reason) {
        if (!running) return;
        stop();
        listener.onFallbackRequired(reason);
    }

    @SuppressLint("MissingPermission")
    private void openCameraInternal(final SurfaceTexture surfaceTexture) {
        if (!running || bgHandler == null) return;
        bgHandler.post(() -> {
            try {
                CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
                if (manager == null) { triggerFallback("CameraManager yok"); return; }
                String[] ids = manager.getCameraIdList();
                if (ids == null || ids.length == 0) { triggerFallback("Kamera bulunamadı"); return; }

                String selectedId = pickCameraId(manager, ids);
                CameraCharacteristics chars = manager.getCameraCharacteristics(selectedId);
                StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) { triggerFallback("Kamera akış haritası yok"); return; }

                bestFpsRange = chooseBestFpsRange(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
                Size yuvSize = chooseBestSize(map.getOutputSizes(ImageFormat.YUV_420_888));
                Size prevSize = chooseBestSize(map.getOutputSizes(SurfaceTexture.class));

                surfaceTexture.setDefaultBufferSize(prevSize.getWidth(), prevSize.getHeight());
                previewSurface = new Surface(surfaceTexture);

                imageReader = ImageReader.newInstance(yuvSize.getWidth(), yuvSize.getHeight(), ImageFormat.YUV_420_888, 2);
                imageReader.setOnImageAvailableListener(reader -> {
                    Image img = null;
                    try {
                        img = reader.acquireLatestImage();
                        if (img != null && running) processYuvImage(img);
                    } catch (Throwable ignored) {
                    } finally {
                        if (img != null) img.close();
                    }
                }, bgHandler);

                listener.onStatusChanged("NATIVE KAMERA AÇILIYOR...", 1);

                manager.openCamera(selectedId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        if (!running) { camera.close(); return; }
                        cameraDevice = camera;
                        createCaptureSession();
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        camera.close();
                        triggerFallback("Kamera bağlantısı kesildi");
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        camera.close();
                        triggerFallback("Camera2 hata kodu: " + error);
                    }
                }, bgHandler);
            } catch (CameraAccessException | RuntimeException e) {
                triggerFallback("Camera2 hatası: " + e.getMessage());
            }
        });
    }

    private void createCaptureSession() {
        if (!running || cameraDevice == null || previewSurface == null || imageReader == null) return;
        try {
            final CaptureRequest.Builder reqBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            reqBuilder.addTarget(previewSurface);
            reqBuilder.addTarget(imageReader.getSurface());
            reqBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            if (bestFpsRange != null) {
                try { reqBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFpsRange); } catch (Throwable ignored) {}
            }

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (!running || cameraDevice == null) return;
                            captureSession = session;
                            try {
                                captureSession.setRepeatingRequest(reqBuilder.build(), null, bgHandler);
                                listener.onStatusChanged("9 BÖLGE AKTİF", 0);
                            } catch (CameraAccessException | RuntimeException e) {
                                triggerFallback("Önizleme başlatılamadı");
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            triggerFallback("Kamera oturumu başarısız");
                        }
                    },
                    bgHandler
            );
        } catch (CameraAccessException | RuntimeException e) {
            triggerFallback("CaptureSession hatası");
        }
    }

    private String pickCameraId(CameraManager manager, String[] ids) throws CameraAccessException {
        String front = null;
        for (String id : ids) {
            Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null) {
                if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) return id;
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) front = id;
            }
        }
        return front != null ? front : ids[0];
    }

    private Range<Integer> chooseBestFpsRange(Range<Integer>[] ranges) {
        if (ranges == null || ranges.length == 0) return null;
        Range<Integer> best = null;
        int bestScore = -1;
        for (Range<Integer> r : ranges) {
            int hi = r.getUpper();
            int lo = r.getLower();
            if (hi > 60) continue;
            int score = hi * 100 + lo;
            if (score > bestScore) { bestScore = score; best = r; }
        }
        return best;
    }

    private Size chooseBestSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(320, 240);
        Size best = sizes[0];
        int bestScore = Integer.MAX_VALUE;
        for (Size s : sizes) {
            int w = s.getWidth(), h = s.getHeight();
            if (w < 160 || h < 120) continue;
            int score = Math.abs(w - 320) + Math.abs(h - 240) + (w > 640 ? 2000 : 0);
            if (score < bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    private void processYuvImage(Image img) {
        receivedAnyFrame = true;
        long now = SystemClock.uptimeMillis();

        frameCounter++;
        long elapsed = now - fpsWindowStart;
        if (elapsed >= 1000L) {
            currentFps = Math.round((frameCounter * 1000f) / elapsed);
            frameCounter = 0;
            fpsWindowStart = now;
            listener.onStatusChanged(currentFps + " FPS | 9-BÖLGE | " + SENS_NAMES[sensIdx], currentFps < 12 ? 1 : 0);
        }

        Image.Plane yPlane = img.getPlanes()[0];
        ByteBuffer yBuf = yPlane.getBuffer();
        int imgW = img.getWidth(), imgH = img.getHeight();
        int rowStride = yPlane.getRowStride(), pixelStride = yPlane.getPixelStride(), limit = yBuf.limit();

        int sIdx = this.sensIdx;
        int thresh = DIFF_THRESH[sIdx];
        int zoneMin = ZONE_MIN[sIdx];
        boolean doMirror = this.mirror;

        Arrays.fill(zoneScore, 0);
        int totalActive = 0;

        for (int gy = 0; gy < H; gy++) {
            int rowZone = (gy < H / 3) ? 0 : ((gy < (H * 2) / 3) ? 3 : 6);
            int srcY = (gy * imgH) / H;
            int rowBase = srcY * rowStride;
            int dstRow = gy * W;

            for (int gx = 0; gx < W; gx++) {
                int colZone = (gx < W / 3) ? 0 : ((gx < (W * 2) / 3) ? 1 : 2);
                int sxGrid = doMirror ? (W - 1 - gx) : gx;
                int srcX = (sxGrid * imgW) / W;
                int idx = rowBase + srcX * pixelStride;
                int lum = (idx >= 0 && idx < limit) ? (yBuf.get(idx) & 0xFF) : 0;

                int pos = dstRow + gx;
                int d = hasPrev ? Math.abs(lum - prevGray[pos]) : 0;
                prevGray[pos] = lum;

                boolean on = hasPrev && (d > thresh);
                activeMask[pos] = on;
                if (on) {
                    zoneScore[rowZone + colZone]++;
                    totalActive++;
                }
            }
        }

        if (!hasPrev) {
            hasPrev = true;
            return;
        }

        int topSum = zoneScore[0] + zoneScore[1] + zoneScore[2];
        int midSum = zoneScore[3] + zoneScore[4] + zoneScore[5];
        int botSum = zoneScore[6] + zoneScore[7] + zoneScore[8];

        // Şerit: önce orta satır (3,4,5), boşsa alt satır (6,7,8)
        int bestLane = trackedLane;
        int bestLaneVal = 0;
        if (midSum >= zoneMin) {
            bestLane = 0;
            bestLaneVal = zoneScore[3];
            for (int c = 1; c < 3; c++) {
                if (zoneScore[3 + c] > bestLaneVal) {
                    bestLaneVal = zoneScore[3 + c];
                    bestLane = c;
                }
            }
        } else if (botSum >= zoneMin) {
            bestLane = 0;
            bestLaneVal = zoneScore[6];
            for (int c = 1; c < 3; c++) {
                if (zoneScore[6 + c] > bestLaneVal) {
                    bestLaneVal = zoneScore[6 + c];
                    bestLane = c;
                }
            }
        }

        boolean laneChanged = false;
        if (bestLaneVal >= zoneMin) {
            if (bestLane == candidateLane) {
                candidateStreak++;
            } else {
                candidateLane = bestLane;
                candidateStreak = 1;
            }
            if (candidateStreak >= 2 && bestLane != trackedLane) {
                trackedLane = bestLane;
                laneChanged = true;
            }
        } else {
            candidateStreak = 0;
        }

        boolean jumpTriggered = false;
        boolean slideTriggered = false;

        if (!laneChanged && topSum >= (zoneMin * 2) && topSum > (midSum * 1.45f) && (now - lastJumpMs) > 550L) {
            lastJumpMs = now;
            jumpTriggered = true;
            overlayView.showBadge("ZIPLA!", Color.argb(235, 14, 165, 233));
        } else if (!laneChanged && botSum >= (zoneMin * 2) && botSum > (topSum * 1.5f) && (now - lastSlideMs) > 600L) {
            lastSlideMs = now;
            slideTriggered = true;
            overlayView.showBadge("EĞİL!", Color.argb(235, 217, 119, 6));
        }

        int bestZone = 0;
        for (int z = 1; z < 9; z++) {
            if (zoneScore[z] > zoneScore[bestZone]) bestZone = z;
        }

        if (((overlayTick++) & 1) == 0 || laneChanged || jumpTriggered || slideTriggered) {
            float zx = ((bestZone % 3) + 0.5f) / 3f;
            float zy = ((bestZone / 3) + 0.5f) / 3f;
            overlayView.updateFrame(activeMask, zx, zy, zoneScore[bestZone] >= zoneMin, trackedLane);
        }

        if (laneChanged || jumpTriggered || slideTriggered || (totalActive > 120 && trackedLane != lastEmittedLane)) {
            lastEmittedLane = trackedLane;
            float zx = ((bestZone % 3) + 0.5f) / 3f;
            float zy = ((bestZone / 3) + 0.5f) / 3f;
            listener.onMotionUpdate(trackedLane, zx, zy, jumpTriggered, slideTriggered, totalActive, currentFps);
        }
    }
}
