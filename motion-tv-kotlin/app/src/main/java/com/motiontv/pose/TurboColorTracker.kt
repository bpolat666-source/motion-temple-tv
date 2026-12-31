package com.motiontv.pose

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import kotlin.math.abs

enum class MotionAction { LEFT, RIGHT, JUMP, DUCK, CENTER }

data class ColorTrackSnapshot(
    val locked: Boolean = false,
    val matchCount: Int = 0,
    val targetLane: Int = 1,          // 0 = Sol, 1 = Orta, 2 = Sag
    val jumpGesture: Boolean = false, // Menude baslatmak icin yukari sicrama/hareket
    val playerX: Float = 0.5f,        // 0..1 aynalanmis X
    val playerY: Float = 0.5f,        // 0..1 Y (kiyafet merkezi)
    val neutralX: Float = 0.5f,
    val leftEnterOffset: Float = 0.095f,
    val rightEnterOffset: Float = 0.095f,
    val baseCenterY: Float = 0.5f,
    val jumpDeltaY: Float = 0.075f,
    val duckDeltaY: Float = 0.085f,
    val sampleY: Int = 128,
    val sampleU: Int = 128,
    val sampleV: Int = 128,
    val sampleRgb: Int = Color.GRAY,
    val statusLabel: String = "Kiyafet rengini tanit",
    val processMs: Int = 0
)

/**
 * 1-2 ms Hizinda Saf YUV Kiyafet Rengi Takip Motoru.
 * Sadece secilen kiyafet renginin (U, V) degerlerine kilitlenir.
 * Dururken bile oyuncuyu kaybetmez, arka plan hareketlerinden etkilenmez.
 */
class TurboColorTracker(
    initialProfile: MotionProfile,
    private val onAction: (MotionAction) -> Unit,
    private val onSnapshot: (ColorTrackSnapshot) -> Unit
) {
    companion object {
        const val PREVIEW_W = 160
        const val PREVIEW_H = 120
        const val GRID_W = 80
        const val GRID_H = 60

        // Gogus ornekleme kutusu (normalize 0..1)
        const val BOX_LEFT = 0.38f
        const val BOX_RIGHT = 0.62f
        const val BOX_TOP = 0.36f
        const val BOX_BOTTOM = 0.64f
    }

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

    @Volatile
    var colorSamplingStep: Boolean = false

    // Yeniden kullanilan ham YUV tamponlari (0 GC)
    private var yBytes = ByteArray(0)
    private var uBytes = ByteArray(0)
    private var vBytes = ByteArray(0)
    private val matchMask = BooleanArray(GRID_W * GRID_H)

    @Volatile
    private var liveNeutralX = initialProfile.neutralX
    @Volatile
    private var liveBaseY = initialProfile.baseCenterY

    private var smoothX = initialProfile.neutralX
    private var smoothY = initialProfile.baseCenterY
    private var currentLane = 1
    private var lastJumpTime = 0L
    private var lastDuckTime = 0L
    private var lastLockTime = 0L

    private val minMatchPixels = 16 // 4800 bloktan en az 16'si kiyafet rengi olmali

    fun applyProfile(newProfile: MotionProfile) {
        profile = newProfile
        liveNeutralX = newProfile.neutralX
        liveBaseY = newProfile.baseCenterY
        smoothX = newProfile.neutralX
        smoothY = newProfile.baseCenterY
    }

    fun applySampledColor(y: Int, u: Int, v: Int, rgb: Int) {
        profile = profile.copy(
            hasColor = true,
            targetY = y,
            targetU = u,
            targetV = v,
            targetRgb = rgb
        )
    }

    fun quickRecenter() {
        liveNeutralX = smoothX.coerceIn(0.25f, 0.75f)
        liveBaseY = smoothY.coerceIn(0.20f, 0.80f)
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

        val prof = profile
        val trackColorActive = prof.hasColor && !colorSamplingStep
        val tY = prof.targetY
        val tU = prof.targetU
        val tV = prof.targetV
        val uvTolSq = prof.uvTolerance * prof.uvTolerance

        // Ornekleme kutusu izgara sinirlari
        val boxGxMin = (BOX_LEFT * GRID_W).toInt()
        val boxGxMax = (BOX_RIGHT * GRID_W).toInt()
        val boxGyMin = (BOX_TOP * GRID_H).toInt()
        val boxGyMax = (BOX_BOTTOM * GRID_H).toInt()

        var sampSumY = 0L
        var sampSumU = 0L
        var sampSumV = 0L
        var sampSumR = 0L
        var sampSumG = 0L
        var sampSumB = 0L
        var sampCount = 0

        var matchCount = 0
        var sumX = 0L
        var sumY = 0L

        for (py in 0 until PREVIEW_H) {
            val gy = py shr 1
            val sampleGridRow = (py and 1) == 0
            val normY = (py * effH) / PREVIEW_H

            for (px in 0 until PREVIEW_W) {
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
                val uRaw = uBytes[uIdx].toInt() and 0xFF
                val vRaw = vBytes[vIdx].toInt() and 0xFF
                val uCentered = uRaw - 128
                val vCentered = vRaw - 128

                var r = yVal + ((1436 * vCentered) shr 10)
                var g = yVal - ((352 * uCentered + 731 * vCentered) shr 10)
                var b = yVal + ((1815 * uCentered) shr 10)
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                var matched = false
                if (sampleGridRow && (px and 1) == 0) {
                    val gx = px shr 1
                    val gIdx = gy * GRID_W + gx

                    // Merkez kutudaki rengi ornekle
                    if (gx in boxGxMin..boxGxMax && gy in boxGyMin..boxGyMax) {
                        sampSumY += yVal
                        sampSumU += uRaw
                        sampSumV += vRaw
                        sampSumR += r
                        sampSumG += g
                        sampSumB += b
                        sampCount++
                    }

                    if (trackColorActive) {
                        val du = uRaw - tU
                        val dv = vRaw - tV
                        val distSq = du * du + dv * dv
                        if (distSq <= uvTolSq && abs(yVal - tY) <= 95) {
                            matched = true
                            matchMask[gIdx] = true
                            matchCount++
                            sumX += gx
                            sumY += gy
                        } else {
                            matchMask[gIdx] = false
                        }
                    } else {
                        matchMask[gIdx] = false
                    }
                } else if (trackColorActive) {
                    matched = matchMask[gy * GRID_W + (px shr 1)]
                }

                // Eslesen kiyafet piksellerini parlak neon yesil/turkuaz vurgula
                if (matched) {
                    r = (r shr 2)
                    g = 255
                    b = ((b + 200) shr 1).coerceAtMost(255)
                }

                previewPixels[py * PREVIEW_W + px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val targetBmp = if (useBufA) previewBufA else previewBufB
        targetBmp.setPixels(previewPixels, 0, PREVIEW_W, 0, 0, PREVIEW_W, PREVIEW_H)
        latestPreview = targetBmp
        useBufA = !useBufA

        // Orneklenen renk ozeti
        val sY = if (sampCount > 0) (sampSumY / sampCount).toInt() else 128
        val sU = if (sampCount > 0) (sampSumU / sampCount).toInt() else 128
        val sV = if (sampCount > 0) (sampSumV / sampCount).toInt() else 128
        val sRgb = if (sampCount > 0) {
            Color.rgb((sampSumR / sampCount).toInt(), (sampSumG / sampCount).toInt(), (sampSumB / sampCount).toInt())
        } else {
            Color.GRAY
        }

        val now = SystemClock.uptimeMillis()
        val isLocked = trackColorActive && matchCount >= minMatchPixels
        var label = when {
            colorSamplingStep -> "GOGSUNU KUTUYA GETIR"
            !prof.hasColor -> "Kiyafet rengini tanit"
            !isLocked -> "Renk araniyor..."
            else -> when (currentLane) {
                0 -> "SOL SERIT"
                2 -> "SAG SERIT"
                else -> "ORTA"
            }
        }

        var jumpGesture = false

        if (isLocked) {
            lastLockTime = now
            val rawX = (sumX.toFloat() / matchCount) / GRID_W
            val rawY = (sumY.toFloat() / matchCount) / GRID_H

            // Cok hizli ve puruzsuz takip
            smoothX += (rawX - smoothX) * 0.68f
            smoothY += (rawY - smoothY) * 0.68f

            if (smoothY < liveBaseY - prof.jumpDeltaY * 0.85f) {
                jumpGesture = true
            }

            if (!calibrationMode) {
                val dx = smoothX - liveNeutralX
                val leftEnter = prof.leftEnterOffset
                val rightEnter = prof.rightEnterOffset

                val newLane = when {
                    dx < -leftEnter -> 0
                    dx > rightEnter -> 2
                    dx > -leftEnter * 0.58f && dx < rightEnter * 0.58f -> 1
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

                val dy = smoothY - liveBaseY
                val canJump = (now - lastJumpTime > 360L) && (now - lastDuckTime > 440L)
                val canDuck = (now - lastDuckTime > 360L) && (now - lastJumpTime > 460L)

                if (canJump && dy < -prof.jumpDeltaY) {
                    lastJumpTime = now
                    label = "ZIPLA!"
                    onAction(MotionAction.JUMP)
                } else if (canDuck && dy > prof.duckDeltaY) {
                    lastDuckTime = now
                    label = "EGIL!"
                    onAction(MotionAction.DUCK)
                }
            } else {
                label = "KILITLENDI ($matchCount)"
            }
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)

        onSnapshot(
            ColorTrackSnapshot(
                locked = isLocked,
                matchCount = matchCount,
                targetLane = currentLane,
                jumpGesture = jumpGesture,
                playerX = smoothX,
                playerY = smoothY,
                neutralX = liveNeutralX,
                leftEnterOffset = prof.leftEnterOffset,
                rightEnterOffset = prof.rightEnterOffset,
                baseCenterY = liveBaseY,
                jumpDeltaY = prof.jumpDeltaY,
                duckDeltaY = prof.duckDeltaY,
                sampleY = sY,
                sampleU = sU,
                sampleV = sV,
                sampleRgb = sRgb,
                statusLabel = label,
                processMs = elapsedMs
            )
        )
    }
}
