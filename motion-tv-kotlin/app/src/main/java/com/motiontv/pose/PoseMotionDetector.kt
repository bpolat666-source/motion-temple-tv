package com.motiontv.pose

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import kotlin.math.abs

enum class MotionAction { LEFT, RIGHT, JUMP, DUCK, CENTER }

data class PoseSnapshot(
    val detected: Boolean = false,
    val targetLane: Int = 1,          // 0 = Sol, 1 = Orta, 2 = Sag
    val handsRaised: Boolean = false, // Eller yukarida (kumandasiz baslat/tekrar)
    val bodyX: Float = 0.5f,          // 0..1 aynalanmis X
    val bodyY: Float = 0.5f,          // 0..1 Y
    val neutralX: Float = 0.5f,
    val neutralY: Float = 0.5f,
    val statusLabel: String = "Kamerada gorunun",
    val points: FloatArray = FloatArray(0) // [x0, y0, x1, y1, ...] mini radar icin
)

class PoseMotionDetector(
    context: Context,
    private val onAction: (MotionAction) -> Unit,
    private val onPoseUpdate: (PoseSnapshot) -> Unit
) {
    private var poseLandmarker: PoseLandmarker? = null

    @Volatile
    private var neutralX: Float? = null
    @Volatile
    private var neutralY: Float? = null

    // Hassasiyet esikleri (normalize 0.0 - 1.0)
    private val laneThreshold = 0.095f
    private val jumpThreshold = 0.065f
    private val duckThreshold = 0.075f

    private var lastVerticalTrigger = 0L
    private val verticalCooldownMs = 360L
    private var currentLane = 1

    // Mini iskelet radari icin secili 11 eklem indeksi
    private val skeletonIndices = intArrayOf(0, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26)

    init {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("pose_landmarker_lite.task")
            .setDelegate(Delegate.CPU)
            .build()

        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(1)
            .setMinPoseDetectionConfidence(0.45f)
            .setMinPosePresenceConfidence(0.45f)
            .setMinTrackingConfidence(0.45f)
            .setResultListener { result, input -> processResult(result, input) }
            .setErrorListener { error ->
                Log.e("PoseMotionDetector", "MediaPipe hatasi: ${error.message}", error)
            }
            .build()

        poseLandmarker = PoseLandmarker.createFromOptions(context, options)
    }

    fun detectAsync(mpImage: MPImage, frameTimeMs: Long) {
        try {
            poseLandmarker?.detectAsync(mpImage, frameTimeMs)
        } catch (e: Exception) {
            Log.e("PoseMotionDetector", "detectAsync hatasi: ${e.message}")
        }
    }

    fun recalibrate() {
        neutralX = null
        neutralY = null
    }

    private fun processResult(result: PoseLandmarkerResult, @Suppress("UNUSED_PARAMETER") input: MPImage) {
        val landmarks = result.landmarks().firstOrNull()
        if (landmarks == null || landmarks.size <= 26) {
            onPoseUpdate(PoseSnapshot(detected = false, targetLane = currentLane, statusLabel = "Kamerada gorunun"))
            return
        }

        val nose = landmarks[0]
        val leftShoulder = landmarks[11]
        val rightShoulder = landmarks[12]
        val leftWrist = landmarks[15]
        val rightWrist = landmarks[16]

        // Aynalama: Oyuncu saga gidince ekranda da saga gider
        val centerX = 1f - ((leftShoulder.x() + rightShoulder.x()) / 2f)
        val centerY = (leftShoulder.y() + rightShoulder.y()) / 2f

        // Eller yukarida mi? (Her iki bilek omuz/burun hizasinin ustunde)
        val handsRaised = leftWrist.y() < leftShoulder.y() - 0.05f &&
                rightWrist.y() < rightShoulder.y() - 0.05f &&
                (leftWrist.y() < nose.y() + 0.06f || rightWrist.y() < nose.y() + 0.06f)

        // Ilk tespitte merkez kalibrasyonu
        if (neutralX == null || neutralY == null) {
            neutralX = centerX
            neutralY = centerY
        }

        val nX = neutralX!!
        val nY = neutralY!!
        val dx = centerX - nX
        val dy = centerY - nY

        // Yavas adaptif Y kalibrasyonu (oyuncu yaklasip uzaklasirsa bozulmasin)
        if (!handsRaised && abs(dy) < jumpThreshold * 0.65f) {
            neutralY = nY + (centerY - nY) * 0.02f
        }

        // Dogrudan serit haritalama (gecikmesiz Sol / Orta / Sag)
        val newLane = when {
            dx < -laneThreshold -> 0
            dx > laneThreshold -> 2
            abs(dx) < laneThreshold * 0.65f -> 1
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

        // Ziplama ve egilme tetikleyicisi
        val now = SystemClock.uptimeMillis()
        var label = when (currentLane) {
            0 -> "SOL SERIT"
            2 -> "SAG SERIT"
            else -> "ORTA"
        }

        if (now - lastVerticalTrigger >= verticalCooldownMs) {
            if (dy < -jumpThreshold && !handsRaised) {
                lastVerticalTrigger = now
                label = "ZIPLA!"
                onAction(MotionAction.JUMP)
            } else if (dy > duckThreshold) {
                lastVerticalTrigger = now
                label = "EGIL!"
                onAction(MotionAction.DUCK)
            }
        }

        if (handsRaised) {
            label = "ELLER YUKARIDA"
        }

        // Mini radar icin normalize koordinat dizisi
        val pts = FloatArray(skeletonIndices.size * 2)
        for (i in skeletonIndices.indices) {
            val lm = landmarks[skeletonIndices[i]]
            pts[i * 2] = 1f - lm.x()
            pts[i * 2 + 1] = lm.y()
        }

        onPoseUpdate(
            PoseSnapshot(
                detected = true,
                targetLane = currentLane,
                handsRaised = handsRaised,
                bodyX = centerX,
                bodyY = centerY,
                neutralX = nX,
                neutralY = neutralY ?: nY,
                statusLabel = label,
                points = pts
            )
        )
    }

    fun close() {
        try {
            poseLandmarker?.close()
        } catch (_: Exception) {
        }
        poseLandmarker = null
    }
}
