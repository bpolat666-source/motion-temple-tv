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

    private static final int W = CameraOverlayView.GRID_W;
    private static final int H = CameraOverlayView.GRID_H;

    private static final float[] SENS_MULT = {2.5f, 1.9f, 1.45f, 1.15f};
    private static final int[] SENS_FLOOR = {19, 13, 9, 6};
    private static final int[] SENS_CLUSTER = {14, 9, 7, 5};
    private static final int[] SENS_JUMP = {12, 8, 6, 5};
    private static final int[] SENS_SLIDE = {14, 10, 8, 6};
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

    private final int[] gray = new int[W * H];
    private final int[] prevGray = new int[W * H];
    private final int[] diffBuf = new int[W * H];
    private final int[] colWeight = new int[W];
    private final boolean[] activeMask = new boolean[W * H];
    private boolean hasPrev = false;

    private float smoothX = 0.5f;
    private float baseY = 0.52f;
    private float prevNx = 0.5f;
    private float prevNy = 0.5f;
    private boolean hasTrackPrev = false;

    // 1 adım = 1 şerit (delta / referans) durumu
    private float anchorX = 0.5f;
    private boolean hasAnchor = false;
    private long lastStepMs = 0L;

    private long lastJumpMs = 0L;
    private long lastSlideMs = 0L;
    private int lastEmittedLane = -1;
    private long lastEmitMs = 0L;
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
        this.lastEmittedLane = this.trackedLane;
        this.anchorX = this.smoothX;
        this.hasAnchor = true;
        overlayView.setLane(this.trackedLane);
    }

    public void start() {
        if (running) return;
        running = true;
        receivedAnyFrame = false;
        hasPrev = false;
        hasTrackPrev = false;
        hasAnchor = false;
        lastStepMs = 0L;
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
        if (bgHandler != null) {
            bgHandler.removeCallbacksAndMessages(null);
        }
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (previewSurface != null) {
                previewSurface.release();
                previewSurface = null;
            }
        } catch (Throwable ignored) {}
        if (bgThread != null) {
            bgThread.quitSafely();
            bgThread = null;
            bgHandler = null;
        }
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
                if (manager == null) {
                    triggerFallback("CameraManager yok");
                    return;
                }
                String[] ids = manager.getCameraIdList();
                if (ids == null || ids.length == 0) {
                    triggerFallback("USB/TV kamera bulunamadı");
                    return;
                }

                String selectedId = pickCameraId(manager, ids);
                CameraCharacteristics chars = manager.getCameraCharacteristics(selectedId);
                StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) {
                    triggerFallback("Kamera akış haritası yok");
                    return;
                }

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
                        if (img != null && running) {
                            processYuvImage(img);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (img != null) img.close();
                    }
                }, bgHandler);

                listener.onStatusChanged("NATIVE KAMERA AÇILIYOR...", 1);

                manager.openCamera(selectedId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        if (!running) {
                            camera.close();
                            return;
                        }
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
                triggerFallback("Camera2 başlatma hatası: " + e.getMessage());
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
                try {
                    reqBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFpsRange);
                } catch (Throwable ignored) {}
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
                                listener.onStatusChanged("NATIVE KAMERA AKTİF", 0);
                            } catch (CameraAccessException | RuntimeException e) {
                                triggerFallback("Önizleme başlatılamadı");
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            triggerFallback("Kamera oturumu yapılandırılamadı");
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
            if (score > bestScore) {
                bestScore = score;
                best = r;
            }
        }
        return best;
    }

    private Size chooseBestSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(320, 240);
        Size best = sizes[0];
        int bestScore = Integer.MAX_VALUE;
        for (Size s : sizes) {
            int w = s.getWidth();
            int h = s.getHeight();
            if (w < 160 || h < 120) continue;
            int score = Math.abs(w - 320) + Math.abs(h - 240);
            if (w > 640) score += 2000;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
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
            String warn = currentFps < 12 ? " (IŞIĞI AÇ!)" : "";
            listener.onStatusChanged(
                    currentFps + " FPS | TURBO | " + SENS_NAMES[sensIdx] + warn,
                    currentFps < 12 ? 1 : 0
            );
        }

        Image.Plane yPlane = img.getPlanes()[0];
        ByteBuffer yBuf = yPlane.getBuffer();
        int imgW = img.getWidth();
        int imgH = img.getHeight();
        int rowStride = yPlane.getRowStride();
        int pixelStride = yPlane.getPixelStride();
        int limit = yBuf.limit();

        int totalDiff = 0;
        boolean doMirror = this.mirror;

        for (int gy = 0; gy < H; gy++) {
            int srcY = (gy * imgH) / H;
            int rowBase = srcY * rowStride;
            int dstRow = gy * W;
            for (int gx = 0; gx < W; gx++) {
                int sxGrid = doMirror ? (W - 1 - gx) : gx;
                int srcX = (sxGrid * imgW) / W;
                int idx = rowBase + srcX * pixelStride;
                int lum = (idx >= 0 && idx < limit) ? (yBuf.get(idx) & 0xFF) : 0;

                int pos = dstRow + gx;
                gray[pos] = lum;
                if (hasPrev) {
                    int d = lum - prevGray[pos];
                    if (d < 0) d = -d;
                    diffBuf[pos] = d;
                    totalDiff += d;
                }
                prevGray[pos] = lum;
            }
        }

        if (!hasPrev) {
            hasPrev = true;
            return;
        }

        int sIdx = this.sensIdx;
        float meanDiff = totalDiff / (float) (W * H);
        int thresh = Math.max(SENS_FLOOR[sIdx], Math.round(meanDiff * SENS_MULT[sIdx] + 4f));

        Arrays.fill(colWeight, 0);
        int totalActive = 0;
        for (int y = 0; y < H; y++) {
            int off = y * W;
            for (int x = 0; x < W; x++) {
                boolean on = diffBuf[off + x] > thresh;
                activeMask[off + x] = on;
                if (on) {
                    colWeight[x]++;
                    totalActive++;
                }
            }
        }

        int bestCol = W / 2;
        int bestWin = 0;
        final int halfWin = 3;
        for (int c = halfWin; c < W - halfWin; c++) {
            int sum = 0;
            for (int k = c - halfWin; k <= c + halfWin; k++) sum += colWeight[k];
            if (sum > bestWin) {
                bestWin = sum;
                bestCol = c;
            }
        }

        boolean trackActive = false;
        boolean jumpTriggered = false;
        boolean slideTriggered = false;
        float ny = 0.5f;

        if (bestWin >= SENS_CLUSTER[sIdx]) {
            int xMin = Math.max(0, bestCol - 5);
            int xMax = Math.min(W - 1, bestCol + 5);
            int sumX = 0, sumY = 0, bandCount = 0;
            int topCount = 0, botCount = 0;

            for (int y = 0; y < H; y++) {
                int off = y * W;
                for (int x = xMin; x <= xMax; x++) {
                    if (activeMask[off + x]) {
                        sumX += x;
                        sumY += y;
                        bandCount++;
                        if (y < 11) topCount++;
                        if (y >= 25) botCount++;
                    }
                }
            }

            if (bandCount >= SENS_CLUSTER[sIdx]) {
                float nx = (sumX / (float) bandCount) / W;
                ny = (sumY / (float) bandCount) / H;

                float vy = hasTrackPrev ? (ny - prevNy) : 0f;
                prevNx = nx;
                prevNy = ny;
                hasTrackPrev = true;

                smoothX = smoothX * 0.22f + nx * 0.78f;
                trackActive = true;

                if (!hasAnchor) {
                    anchorX = smoothX;
                    hasAnchor = true;
                }

                float stepDelta = smoothX - anchorX;
                float stepThreshold = (sIdx == 3) ? 0.085f : (sIdx == 2) ? 0.105f : 0.13f;
                int lane = trackedLane;

                if ((now - lastStepMs) > 380L) {
                    if (stepDelta > stepThreshold && lane < 2) {
                        lane++;
                        anchorX = smoothX;
                        lastStepMs = now;
                    } else if (stepDelta < -stepThreshold && lane > 0) {
                        lane--;
                        anchorX = smoothX;
                        lastStepMs = now;
                    } else {
                        anchorX = anchorX * 0.94f + smoothX * 0.06f;
                    }
                }
                trackedLane = lane;

                boolean isJump = (topCount >= SENS_JUMP[sIdx]) || (ny < baseY - 0.11f) || (vy < -0.075f);
                boolean isSlide = ((botCount >= SENS_SLIDE[sIdx]) && topCount < 4) || (ny > baseY + 0.12f) || (vy > 0.085f && topCount < 4);

                if (isJump && (now - lastJumpMs) > 300L) {
                    lastJumpMs = now;
                    jumpTriggered = true;
                    overlayView.showBadge("ZIPLA!", Color.argb(235, 14, 165, 233));
                } else if (isSlide && (now - lastSlideMs) > 300L) {
                    lastSlideMs = now;
                    slideTriggered = true;
                    overlayView.showBadge("EĞİL!", Color.argb(235, 217, 119, 6));
                } else {
                    baseY = baseY * 0.95f + ny * 0.05f;
                }
            }
        } else {
            hasTrackPrev = false;
        }

        if (((overlayTick++) & 1) == 0 || jumpTriggered || slideTriggered || trackedLane != lastEmittedLane) {
            overlayView.updateFrame(activeMask, smoothX, ny, trackActive, trackedLane);
        }

        boolean stateChanged = (trackedLane != lastEmittedLane) || jumpTriggered || slideTriggered;
        boolean menuPulse = (totalActive > 110) && ((now - lastEmitMs) >= 120L);
        if (stateChanged || menuPulse) {
            lastEmittedLane = trackedLane;
            lastEmitMs = now;
            listener.onMotionUpdate(trackedLane, smoothX, ny, jumpTriggered, slideTriggered, totalActive, currentFps);
        }
    }
}
