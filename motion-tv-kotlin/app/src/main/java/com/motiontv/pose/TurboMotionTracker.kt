package com.motiontv.pose

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import kotlin.math.abs

enum class MotionAction { LEFT, RIGHT, JUMP, DUCK, CENTER }

data class MotionSnapshot(
    val active: Boolean = false,
    val hasMotionNow: Boolean = false,
    val motionCount: Int = 0,
    val targetLane: Int = 1,          // 0 = Sol, 1 = Orta, 2 = Sag
    val topMotion: Boolean = false,   // El sallama (baslat/sec)
    val playerX: Float = 0.5f,        // 0..1 aynalanmis X (yumusatilmis)
    val rawX: Float = 0.5f,           // 0..1 aynalanmis ham X
    val topY: Float = 0.35f,          // 0..1 hareketin ust siniri (bas/omuz)
    val meanY: Float = 0.52f,         // 0..1 hareketin agirlik merkezi Y
    val neutralX: Float = 0.5f,
    val leftEnterOffset: Float = 0.095f,
    val rightEnterOffset: Float = 0.095f,
    val baseTopY: Float = 0.35f,
    val jumpDeltaY: Float = 0.072f,
    val duckDeltaY: Float = 0.082f,
    val statusLabel: String = "Kamerada hareket et",
    val processMs: Int = 0
)

/**
 * 0-Gecikmeli (1-2 ms) YUV Hareket & Kisisel Kalibrasyonlu Takip Motoru.
 */
class TurboMotionTracker(
    initialProfile: MotionProfile,
    private val onAction: (MotionAction) -> Unit,
    private val onSnapshot: (MotionSnapshot) -> Unit
) {
    companion object {
        const val PREVIEW_W = 160
        const val PREVIEW_H = 120
        const val GRID_W = 80
        const val GRID_H = 60
    }

    // Cift tamponlu (double-buffered) onizleme: sifir GC duraklamasi
    private val previewBufA = Bitmap.createBitmap(PREVIEW_W, PREVIEW_H, Bitmap.Config.ARGB_8888)
    private val previewBufB = Bitmap.createBitmap(PREVIEW_W, PREVIEW_H, Bitmap.Config.ARGB_8888)
    private var useBufA = true
    private val previewPixels = IntArray(PREVIEW_W * PREVIEW_H)

    @Volatile
    var latestPreview: Bitmap? = null
        private set

    @Volatile
    var profile: MotionProfile = initialProfile
        private set

    @Volatile
    var calibrationMode: Boolean = false

    // Yeniden kullanilan ham YUV dizileri
    private var yBytes = ByteArray(0)
    private var uBytes = ByteArray(0)
    private var vBytes = ByteArray(0)

    // 80x60 parlaklik (Y) izgarasi
    private val currLuma = IntArray(GRID_W * GRID_H)
    private val prevLuma = IntArray(GRID_W * GRID_H)
    private val motionMask = BooleanArray(GRID_W * GRID_H)
    private val rowCounts = IntArray(GRID_H)
    private var hasPrevFrame = false

    // Anlik calisma referanslari
    @Volatile
    private var liveNeutralX = initialProfile.neutralX
    @Volatile
    private var liveBaseTopY = initialProfile.baseTopY
    @Volatile
    private var liveBaseMeanY = initialProfile.baseMeanY
    @Volatile
    private var hasBaseline = initialProfile.calibrated

    private var smoothX = initialProfile.neutralX
    private var currentLane = 1
    private var lastJumpTime = 0L
    private var lastDuckTime = 0L
    private var lastMotionTime = 0L

    private val pixelDiffThreshold = 20
    private val minMotionPixels = 20

    fun applyProfile(newProfile: MotionProfile) {
        profile = newProfile
        liveNeutralX = newProfile.neutralX
        liveBaseTopY = newProfile.baseTopY
        liveBaseMeanY = newProfile.baseMeanY
        hasBaseline = true
    }

    fun quickRecenter() {
        liveNeutralX = smoothX.coerceIn(0.28f, 0.72f)
        if (!profile.calibrated) {
            hasBaseline = false
        }
    }

    fun processImageProxy(imageProxy: ImageProxy) {
        val startNs = System.nanoTime()
        val planes = imageProxy.planes
        if (planes.size < 3) return

        val srcW = imageProxy.width
        val srcH = imageProxy.height
        if (srcW <= 0 || srcH <= 0) return

        val rotation = imageProxy.imageInfo.rotationDegrees

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yLen = yBuf.remaining()
        val uLen = uBuf.remaining()
        val vLen = vBuf.remaining()

        if (yBytes.size < yLen) yBytes = ByteArray(yLen)
        if (uBytes.size < uLen) uBytes = ByteArray(uLen)
        if (vBytes.size < vLen) vBytes = ByteArray(vLen)

        yBuf.get(yBytes, 0, yLen)
        uBuf.get(uBytes, 0, uLen)
        vBuf.get(vBytes, 0, vLen)

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uvRowStride = uPlane.rowStride
        val uvPixStride = uPlane.pixelStride

        val swapWH = (rotation == 90 || rotation == 270)
        val effW = if (swapWH) srcH else srcW
        val effH = if (swapWH) srcW else srcH

        var motionCount = 0
        var topBandMotion = 0
        var sumX = 0L
        var sumY = 0L
        for (r in 0 until GRID_H) rowCounts[r] = 0

        for (py in 0 until PREVIEW_H) {
            val gy = py shr 1
            val sampleGridRow = (py and 1) == 0
            val normY = (py * effH) / PREVIEW_H

            for (px in 0 until PREVIEW_W) {
                // Yatay aynalama
                val mirX = ((PREVIEW_W - 1 - px) * effW) / PREVIEW_W

                val sx: Int
                val sy: Int
                when (rotation) {
                    90 -> {
                        sx = normY
                        sy = srcH - 1 - mirX
                    }
                    180 -> {
                        sx = srcW - 1 - mirX
                        sy = srcH - 1 - normY
                    }
                    270 -> {
                        sx = srcW - 1 - normY
                        sy = mirX
                    }
                    else -> {
                        sx = mirX
                        sy = normY
                    }
                }

                val clampedX = sx.coerceIn(0, srcW - 1)
                val clampedY = sy.coerceIn(0, srcH - 1)

                val yIdx = (clampedY * yRowStride + clampedX * yPixStride).coerceIn(0, yLen - 1)
                val uvIdx = ((clampedY shr 1) * uvRowStride + (clampedX shr 1) * uvPixStride)
                val uIdx = uvIdx.coerceIn(0, uLen - 1)
                val vIdx = uvIdx.coerceIn(0, vLen - 1)

                val yVal = yBytes[yIdx].toInt() and 0xFF
                val uVal = (uBytes[uIdx].toInt() and 0xFF) - 128
                val vVal = (vBytes[vIdx].toInt() and 0xFF) - 128

                var r = yVal + ((1436 * vVal) shr 10)
                var g = yVal - ((352 * uVal + 731 * vVal) shr 10)
                var b = yVal + ((1815 * uVal) shr 10)
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                var isMoving = false
                if (sampleGridRow && (px and 1) == 0) {
                    val gx = px shr 1
                    val gIdx = gy * GRID_W + gx
                    if (hasPrevFrame) {
                        val diff = abs(yVal - prevLuma[gIdx])
                        if (diff > pixelDiffThreshold) {
                            isMoving = true
                            motionMask[gIdx] = true
                            motionCount++
                            sumX += gx
                            sumY += gy
                            rowCounts[gy]++
                            if (gy < (GRID_H * 36) / 100) {
                                topBandMotion++
                            }
                        } else {
                            motionMask[gIdx] = false
                        }
                    }
                    currLuma[gIdx] = yVal
                } else if (hasPrevFrame) {
                    isMoving = motionMask[gy * GRID_W + (px shr 1)]
                }

                if (isMoving) {
                    r = (r shr 2)
                    g = ((g + 255) shr 1).coerceAtMost(255)
                    b = ((b + 220) shr 1).coerceAtMost(255)
                }

                previewPixels[py * PREVIEW_W + px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        System.arraycopy(currLuma, 0, prevLuma, 0, currLuma.size)
        hasPrevFrame = true

        val targetBmp = if (useBufA) previewBufA else previewBufB
        targetBmp.setPixels(previewPixels, 0, PREVIEW_W, 0, 0, PREVIEW_W, PREVIEW_H)
        latestPreview = targetBmp
        useBufA = !useBufA

        val now = SystemClock.uptimeMillis()
        val prof = profile
        var rawCenterX = smoothX
        var topYNorm = liveBaseTopY
        var meanYNorm = liveBaseMeanY
        var label = when (currentLane) {
            0 -> "SOL SERIT"
            2 -> "SAG SERIT"
            else -> "ORTA"
        }

        val hasMotion = motionCount >= minMotionPixels
        if (hasMotion) {
            lastMotionTime = now
            rawCenterX = (sumX.toFloat() / motionCount) / GRID_W
            meanYNorm = (sumY.toFloat() / motionCount) / GRID_H

            // Ust %8 sinir (gurultuye dayanikli bas/omuz tepesi)
            val targetRank = (motionCount * 8 / 100).coerceAtLeast(3)
            var acc = 0
            var topRow = GRID_H / 2
            for (r in 0 until GRID_H) {
                acc += rowCounts[r]
                if (acc >= targetRank) {
                    topRow = r
                    break
                }
            }
            topYNorm = topRow.toFloat() / GRID_H
            smoothX += (rawCenterX - smoothX) * 0.62f

            if (!calibrationMode) {
                if (!hasBaseline) {
                    liveBaseTopY = topYNorm
                    liveBaseMeanY = meanYNorm
                    hasBaseline = true
                }

                val dx = smoothX - liveNeutralX
                val leftEnter = prof.leftEnterOffset
                val rightEnter = prof.rightEnterOffset

                val newLane = when {
                    dx < -leftEnter -> 0
                    dx > rightEnter -> 2
                    dx > -leftEnter * 0.60f && dx < rightEnter * 0.60f -> 1
                    else -> currentLane
                }

                if (newLane != currentLane) {
                    currentLane = newLane
                    when (currentLane) {
                        0 -> onAction(MotionAction.LEFT)
                        1 -> onAction(MotionAction.CENTER)
                        2 -> onAction(MotionAction.RIGHT)
                    }
                }

                label = when (currentLane) {
                    0 -> "SOL SERIT"
                    2 -> "SAG SERIT"
                    else -> "ORTA"
                }

                val dTop = topYNorm - liveBaseTopY
                val dMean = meanYNorm - liveBaseMeanY

                val canJump = (now - lastJumpTime > 400L) && (now - lastDuckTime > 500L)
                val canDuck = (now - lastDuckTime > 400L) && (now - lastJumpTime > 520L)

                if (canJump && dTop < -prof.jumpDeltaY && motionCount >= 36) {
                    lastJumpTime = now
                    label = "ZIPLA!"
                    onAction(MotionAction.JUMP)
                } else if (canDuck && dTop > prof.duckDeltaY && dMean > prof.duckMeanDeltaY && motionCount >= 30) {
                    lastDuckTime = now
                    label = "EGIL!"
                    onAction(MotionAction.DUCK)
                } else if (abs(dTop) < prof.jumpDeltaY * 0.65f) {
                    // Kisisel profil etrafinda hafif adaptasyon (asiri kaymayi onler)
                    val targetTop = liveBaseTopY + (topYNorm - liveBaseTopY) * 0.025f
                    val targetMean = liveBaseMeanY + (meanYNorm - liveBaseMeanY) * 0.025f
                    if (prof.calibrated) {
                        liveBaseTopY = targetTop.coerceIn(prof.baseTopY - 0.045f, prof.baseTopY + 0.045f)
                        liveBaseMeanY = targetMean.coerceIn(prof.baseMeanY - 0.045f, prof.baseMeanY + 0.045f)
                    } else {
                        liveBaseTopY = targetTop
                        liveBaseMeanY = targetMean
                    }
                }
            } else {
                label = "KALIBRASYON"
            }
        } else if (now - lastMotionTime > 2000L) {
            label = "Hareket bekleniyor"
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)

        onSnapshot(
            MotionSnapshot(
                active = (now - lastMotionTime) < 1200L,
                hasMotionNow = hasMotion,
                motionCount = motionCount,
                targetLane = currentLane,
                topMotion = topBandMotion >= 18,
                playerX = smoothX,
                rawX = rawCenterX,
                topY = topYNorm,
                meanY = meanYNorm,
                neutralX = liveNeutralX,
                leftEnterOffset = prof.leftEnterOffset,
                rightEnterOffset = prof.rightEnterOffset,
                baseTopY = liveBaseTopY,
                jumpDeltaY = prof.jumpDeltaY,
                duckDeltaY = prof.duckDeltaY,
                statusLabel = label,
                processMs = elapsedMs
            )
        )
    }
}
