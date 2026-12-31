package com.motiontv.pose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var gameView: TempleGameView
    private lateinit var soundEngine: SoundEngine
    private var motionDetector: PoseMotionDetector? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                gameView.cameraNotice = ""
                startCamera()
            } else {
                gameView.cameraNotice = "Kamera izni yok (Kumanda ile oynanabilir)"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        soundEngine = SoundEngine()
        gameView = TempleGameView(
            context = this,
            sound = soundEngine,
            onRequestRecalibrate = { motionDetector?.recalibrate() }
        )
        gameView.setOnClickListener {
            gameView.onConfirmAction()
        }
        setContentView(gameView)

        try {
            motionDetector = PoseMotionDetector(
                context = this,
                onAction = { action -> gameView.handleMotionAction(action) },
                onPoseUpdate = { snapshot -> gameView.updatePose(snapshot) }
            )
        } catch (e: Exception) {
            gameView.cameraNotice = "Pose baslatilamadi: ${e.message}"
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> {
                gameView.onConfirmAction()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                gameView.moveLaneStep(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                gameView.moveLaneStep(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                gameView.triggerJump()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                gameView.triggerSlide()
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                motionDetector?.recalibrate()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val cameraProvider = providerFuture.get()

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(320, 240),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    try {
                        val rawBitmap = imageProxy.toBitmap()
                        val rotation = imageProxy.imageInfo.rotationDegrees
                        val bitmap = if (rotation != 0) {
                            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                            Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
                        } else {
                            rawBitmap
                        }
                        val mpImage = BitmapImageBuilder(bitmap).build()
                        motionDetector?.detectAsync(mpImage, SystemClock.uptimeMillis())
                    } catch (_: Exception) {
                    } finally {
                        imageProxy.close()
                    }
                }

                val selector = when {
                    cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                    else -> CameraSelector.Builder().build()
                }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, selector, imageAnalysis)
                gameView.cameraNotice = ""
            } catch (e: Exception) {
                gameView.cameraNotice = "Kamera bulunamadi (Kumanda aktif)"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onPause() {
        super.onPause()
        soundEngine.stopMusic()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        motionDetector?.close()
        soundEngine.release()
    }
}
