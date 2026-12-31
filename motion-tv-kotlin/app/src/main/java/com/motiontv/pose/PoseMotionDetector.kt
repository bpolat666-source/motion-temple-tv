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

class PoseMotionDetector(
    context: Context,
    private val onAction: (MotionAction) -> Unit
) {
    private var poseLandmarker: PoseLandmarker? = null

    // Otomatik kalibrasyon merkezi
    private var neutralX: Float? = null
    private var neutralY: Float? = null

    // Hassasiyet esikleri (0.0 - 1.0 normalize koordinat)
    private val horizontalThreshold = 0.11f  // Saga / sola kayma hassasiyeti
    private val jumpThreshold = 0.08f        // Yukari ziplama hassasiyeti
    private val duckThreshold = 0.10f        // Asagi egilme hassasiyeti

    // Tekrar tetiklenme engeli (ms)
    private var lastTriggerTime = 0L
    private val cooldownMs = 280L

    init {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("pose_landmarker_lite.task")
            .setDelegate(Delegate.CPU) // Android TV GPU surucu cokmelerini onler
            .build()

        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(1)
            .setMinPoseDetectionConfidence(0.5f)
            .setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result, input -> processResult(result, input) }
            .setErrorListener { error ->
                Log.e("PoseMotionDetector", "MediaPipe hatasi: ${error.message}", error)
            }
            .build()

        poseLandmarker = PoseLandmarker.createFromOptions(context, options)
    }

    fun detectAsync(mpImage: MPImage, frameTimeMs: Long) {
        poseLandmarker?.detectAsync(mpImage, frameTimeMs)
    }

    fun recalibrate() {
        neutralX = null
        neutralY = null
    }

    private fun processResult(result: PoseLandmarkerResult, @Suppress("UNUSED_PARAMETER") input: MPImage) {
        val landmarks = result.landmarks().firstOrNull() ?: return
        if (landmarks.size <= 12) return

        val leftShoulder = landmarks[11]
        val rightShoulder = landmarks[12]

        // Kamera aynalamasi icin X ters cevrilir (1 - x)
        val shoulderCenterX = 1f - ((leftShoulder.x() + rightShoulder.x()) / 2f)
        val shoulderCenterY = (leftShoulder.y() + rightShoulder.y()) / 2f

        // Ilk karede oyuncunun baslangic merkezini kaydet
        if (neutralX == null || neutralY == null) {
            neutralX = shoulderCenterX
            neutralY = shoulderCenterY
            return
        }

        val dx = shoulderCenterX - neutralX!!
        val dy = shoulderCenterY - neutralY!! // Negatif: yukari, Pozitif: asagi
        val now = SystemClock.uptimeMillis()

        if (now - lastTriggerTime < cooldownMs) return

        val action = when {
            dy < -jumpThreshold -> MotionAction.JUMP
            dy > duckThreshold -> MotionAction.DUCK
            dx < -horizontalThreshold -> MotionAction.LEFT
            dx > horizontalThreshold -> MotionAction.RIGHT
            abs(dx) < horizontalThreshold * 0.5f && abs(dy) < 0.04f -> MotionAction.CENTER
            else -> return
        }

        if (action != MotionAction.CENTER) {
            lastTriggerTime = now
        }
        onAction(action)
    }

    fun close() {
        poseLandmarker?.close()
        poseLandmarker = null
    }
}
