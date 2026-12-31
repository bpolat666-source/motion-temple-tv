package com.motiontv.pose

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var gameView: TempleGameView
    private lateinit var soundEngine: SoundEngine
    private lateinit var colorTracker: TurboColorTracker
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var frameCounter = 0
    private var fpsWindowStart = 0L

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                gameView.cameraNotice = "Kamera aciliyor..."
                startCamera()
            } else {
                gameView.cameraNotice = "Kamera izni yok (Kumanda aktif)"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val prefs = getSharedPreferences("motion_temple_prefs", Context.MODE_PRIVATE)
        val savedProfile = MotionProfile.loadFrom(prefs)

        soundEngine = SoundEngine()
        gameView = TempleGameView(
            context = this,
            sound = soundEngine,
            initialProfile = savedProfile,
            onCalibrationStateChanged = { calibrating, samplingColor ->
                colorTracker.calibrationMode = calibrating
                colorTracker.colorSamplingStep = samplingColor
            },
            onColorSampled = { y, u, v, rgb ->
                colorTracker.applySampledColor(y, u, v, rgb)
            },
            onProfileSaved = { newProfile ->
                colorTracker.applyProfile(newProfile)
            },
            onRequestQuickRecenter = {
                colorTracker.quickRecenter()
            }
        )

        colorTracker = TurboColorTracker(
            initialProfile = savedProfile,
            onAction = { action -> gameView.handleMotionAction(action) },
            onSnapshot = { snap -> gameView.updateTrack(snap) }
        )
        gameView.previewProvider = { colorTracker.latestPreview }

        gameView.setOnClickListener {
            gameView.onConfirmAction()
        }
        setContentView(gameView)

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
                gameView.onMenuVerticalNav(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                gameView.onMenuVerticalNav(1)
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                gameView.startCalibrationWizard()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (gameView.cancelCalibrationToMenu()) {
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val cameraProvider = providerFuture.get()
                if (cameraProvider.availableCameraInfos.isEmpty()) {
                    gameView.cameraNotice = "USB Kamera yok (Kumanda aktif)"
                    return@addListener
                }

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(320, 240),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()

                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()

                imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    try {
                        if (gameView.cameraResLabel.isEmpty()) {
                            gameView.cameraResLabel = "(${imageProxy.width}x${imageProxy.height})"
                        }
                        colorTracker.processImageProxy(imageProxy)

                        val now = SystemClock.uptimeMillis()
                        frameCounter++
                        if (fpsWindowStart == 0L) fpsWindowStart = now
                        if (now - fpsWindowStart >= 1000L) {
                            gameView.cameraFps = frameCounter
                            frameCounter = 0
                            fpsWindowStart = now
                        }
                    } catch (e: Exception) {
                        gameView.cameraNotice = "Kare hatasi: ${e.javaClass.simpleName}"
                    } finally {
                        imageProxy.close()
                    }
                }

                val selector = when {
                    cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                    else -> CameraSelector.Builder()
                        .addCameraFilter { cameras -> if (cameras.isNotEmpty()) listOf(cameras.first()) else emptyList() }
                        .build()
                }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, selector, imageAnalysis)
                gameView.cameraNotice = ""
            } catch (e: Exception) {
                gameView.cameraNotice = "Kamera acilamadi (Kumanda aktif)"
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
        soundEngine.release()
    }
}
