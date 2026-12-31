package com.motiontv.pose

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.widget.TextView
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

    private lateinit var statusText: TextView
    private lateinit var motionDetector: PoseMotionDetector
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else statusText.text = "Kamera izni gerekli"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        statusText = TextView(this).apply {
            text = "Kamera hazirlaniyor...\n(OK tusu: Kalibrasyon)"
            textSize = 42f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER
            keepScreenOn = true
            setOnClickListener {
                motionDetector.recalibrate()
                text = "Kalibre edildi!"
            }
        }
        setContentView(statusText)

        motionDetector = PoseMotionDetector(this) { action ->
            runOnUiThread {
                statusText.text = when (action) {
                    MotionAction.LEFT -> "⬅️ SOL"
                    MotionAction.RIGHT -> "➡️ SAG"
                    MotionAction.JUMP -> "⬆️ ZIPLA"
                    MotionAction.DUCK -> "⬇️ EGIL"
                    MotionAction.CENTER -> "⏺️ MERKEZ"
                }
            }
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
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            motionDetector.recalibrate()
            statusText.text = "Kalibre edildi!"
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val cameraProvider = providerFuture.get()

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(320, 240), // En dusuk gecikme icin dusuk cozunurluk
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
                    motionDetector.detectAsync(mpImage, SystemClock.uptimeMillis())
                } finally {
                    imageProxy.close()
                }
            }

            // On kamera -> Arka kamera -> Harici USB kamera (Android TV)
            val selector = when {
                cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                else -> CameraSelector.Builder().build()
            }

            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(this, selector, imageAnalysis)
            runOnUiThread {
                statusText.text = "Hazir! Hareket edin\n(OK tusu: Kalibrasyon)"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        motionDetector.close()
    }
}
