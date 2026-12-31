package com.motiontv.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

enum class GameState { MENU, CALIBRATING, PLAYING, GAME_OVER }
enum class ObstacleType { LOW_BARRIER, HIGH_BEAM, FULL_PILLAR }

data class Obstacle(
    var lane: Int,
    var z: Float,
    val type: ObstacleType
)

data class Coin(
    var lane: Int,
    var z: Float,
    var yOffset: Float = 0f,
    var collected: Boolean = false
)

data class Particle(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var life: Float,
    val color: Int,
    val size: Float
)

class TempleGameView(
    context: Context,
    private val sound: SoundEngine,
    initialProfile: MotionProfile,
    private val onCalibrationStateChanged: (calibrating: Boolean, samplingColor: Boolean) -> Unit,
    private val onColorSampled: (y: Int, u: Int, v: Int, rgb: Int) -> Unit,
    private val onProfileSaved: (MotionProfile) -> Unit,
    private val onRequestQuickRecenter: () -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    @Volatile
    private var running = false
    private var gameThread: Thread? = null

    private val prefs = context.getSharedPreferences("motion_temple_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var gameState = GameState.MENU
    @Volatile
    private var currentProfile = initialProfile
    @Volatile
    private var trackSnapshot = ColorTrackSnapshot()
    @Volatile
    var previewProvider: (() -> Bitmap?)? = null
    @Volatile
    var cameraNotice: String = "Kamera baslatiliyor..."
    @Volatile
    var cameraFps: Int = 0
    @Volatile
    var cameraResLabel: String = ""

    // Ilk acilista renk kayitli degilse "KIYAFET RENGINI TANIT" secili gelir
    private var menuSelectedIndex = if (initialProfile.hasColor) 0 else 1

    private val calibrationWizard = CalibrationWizard(
        sound = sound,
        onColorLocked = { y, u, v, rgb ->
            onColorSampled(y, u, v, rgb)
            onCalibrationStateChanged(true, false)
        },
        onFinished = { newProfile ->
            currentProfile = newProfile
            newProfile.saveTo(prefs)
            onProfileSaved(newProfile)
            onCalibrationStateChanged(false, false)
            menuSelectedIndex = 0
            startOrRestartGame()
        }
    )

    // Oyuncu durumu
    private var targetLane = 1
    private var visualLane = 1f
    private var jumpY = 0f
    private var jumpVelocity = 0f
    private var slideTimer = 0f
    private var runAnimPhase = 0f

    // Oyun hizi ve skor
    private var speed = 0.56f
    private var distanceMeters = 0f
    private var coinsCollected = 0
    private var score = 0
    private var bestScore = prefs.getInt("best_score", 0)
    private var roadOffset = 0f
    private var spawnTimer = 0f
    private var screenShake = 0f
    private var toastMsg = ""
    private var toastTimer = 0f

    private var startProgress = 0f
    private var stateLockTimer = 0f

    private val obstacles = mutableListOf<Obstacle>()
    private val coins = mutableListOf<Coin>()
    private val particles = mutableListOf<Particle>()
    private val lock = Any()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val roadPath = Path()
    private val rectF = RectF()
    private var skyGradient: LinearGradient? = null
    private var lastW = 0
    private var lastH = 0

    init {
        holder.setFixedSize(960, 540)
        holder.addCallback(this)
        isFocusable = true
        keepScreenOn = true
    }

    fun startCalibrationWizard() {
        synchronized(lock) {
            sound.stopMusic()
            calibrationWizard.reset()
            gameState = GameState.CALIBRATING
            startProgress = 0f
            onCalibrationStateChanged(true, true)
        }
    }

    fun cancelCalibrationToMenu(): Boolean {
        synchronized(lock) {
            if (gameState == GameState.CALIBRATING) {
                gameState = GameState.MENU
                onCalibrationStateChanged(false, false)
                return true
            }
            return false
        }
    }

    fun onMenuVerticalNav(delta: Int) {
        synchronized(lock) {
            if (gameState == GameState.MENU || gameState == GameState.GAME_OVER) {
                menuSelectedIndex = (menuSelectedIndex + delta).coerceIn(0, 1)
                startProgress = 0f
                sound.playLane()
            } else if (gameState == GameState.PLAYING) {
                if (delta < 0) triggerJump() else triggerSlide()
            }
        }
    }

    fun onConfirmAction() {
        synchronized(lock) {
            when (gameState) {
                GameState.MENU, GameState.GAME_OVER -> {
                    if (menuSelectedIndex == 0) {
                        startOrRestartGame()
                    } else {
                        startCalibrationWizard()
                    }
                }
                GameState.CALIBRATING -> {
                    calibrationWizard.skipCurrentStep()
                }
                GameState.PLAYING -> {
                    onRequestQuickRecenter()
                    showToast("Merkez sifirlandi!")
                }
            }
        }
    }

    fun showToast(msg: String) {
        synchronized(lock) {
            toastMsg = msg
            toastTimer = 1.4f
        }
    }

    fun updateTrack(snapshot: ColorTrackSnapshot) {
        trackSnapshot = snapshot
        if (gameState == GameState.PLAYING && snapshot.locked) {
            synchronized(lock) {
                if (targetLane != snapshot.targetLane) {
                    targetLane = snapshot.targetLane
                    sound.playLane()
                }
            }
        }
    }

    fun handleMotionAction(action: MotionAction) {
        synchronized(lock) {
            if (gameState != GameState.PLAYING) return
            when (action) {
                MotionAction.LEFT -> setLane(0)
                MotionAction.CENTER -> setLane(1)
                MotionAction.RIGHT -> setLane(2)
                MotionAction.JUMP -> triggerJump()
                MotionAction.DUCK -> triggerSlide()
            }
        }
    }

    fun moveLaneStep(delta: Int) {
        synchronized(lock) {
            if (gameState != GameState.PLAYING) return
            val next = (targetLane + delta).coerceIn(0, 2)
            if (next != targetLane) {
                targetLane = next
                sound.playLane()
            }
        }
    }

    private fun setLane(lane: Int) {
        val clamped = lane.coerceIn(0, 2)
        if (targetLane != clamped) {
            targetLane = clamped
            sound.playLane()
        }
    }

    fun triggerJump() {
        synchronized(lock) {
            if (gameState != GameState.PLAYING) return
            if (jumpY <= 0.03f) {
                jumpVelocity = 2.75f
                slideTimer = 0f
                sound.playJump()
            }
        }
    }

    fun triggerSlide() {
        synchronized(lock) {
            if (gameState != GameState.PLAYING) return
            slideTimer = 0.72f
            if (jumpY > 0f) {
                jumpVelocity = -3.0f
            }
            sound.playSlide()
        }
    }

    fun startOrRestartGame() {
        synchronized(lock) {
            gameState = GameState.PLAYING
            onCalibrationStateChanged(false, false)
            targetLane = 1
            visualLane = 1f
            jumpY = 0f
            jumpVelocity = 0f
            slideTimer = 0f
            speed = 0.56f
            distanceMeters = 0f
            coinsCollected = 0
            score = 0
            spawnTimer = 0.65f
            screenShake = 0f
            startProgress = 0f
            obstacles.clear()
            coins.clear()
            particles.clear()
            sound.playStart()
            sound.startMusic()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        gameThread = Thread(this, "TempleGameLoop").apply { start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        try {
            gameThread?.join(500)
        } catch (_: InterruptedException) {
        }
        sound.stopMusic()
    }

    override fun run() {
        var lastTime = System.nanoTime()
        while (running) {
            val now = System.nanoTime()
            val dt = ((now - lastTime) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastTime = now

            update(dt)

            val canvas = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    holder.lockHardwareCanvas()
                } else {
                    holder.lockCanvas()
                }
            } catch (_: Exception) {
                try {
                    holder.lockCanvas()
                } catch (_: Exception) {
                    null
                }
            }

            if (canvas != null) {
                try {
                    drawFrame(canvas)
                } finally {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (_: Exception) {
                    }
                }
            }

            val frameMs = (System.nanoTime() - now) / 1_000_000L
            if (frameMs < 16L) {
                try {
                    Thread.sleep(16L - frameMs)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun update(dt: Float) {
        synchronized(lock) {
            val snap = trackSnapshot
            if (stateLockTimer > 0f) stateLockTimer -= dt
            if (screenShake > 0f) screenShake = max(0f, screenShake - dt * 2.5f)
            if (toastTimer > 0f) toastTimer = max(0f, toastTimer - dt)

            if (gameState == GameState.CALIBRATING) {
                roadOffset = (roadOffset + dt * 0.18f) % 1f
                calibrationWizard.update(dt, snap)
                return
            }

            if (gameState == GameState.MENU || gameState == GameState.GAME_OVER) {
                roadOffset = (roadOffset + dt * 0.28f) % 1f
                // Renk kilitliyse ziplayarak (kumandasiz) secili butonu baslat
                if (stateLockTimer <= 0f && snap.locked && snap.jumpGesture) {
                    startProgress += dt * 2.8f
                    if (startProgress >= 1f) {
                        if (menuSelectedIndex == 0) startOrRestartGame() else startCalibrationWizard()
                    }
                } else {
                    startProgress = max(0f, startProgress - dt * 1.3f)
                }
                updateParticles(dt)
                return
            }

            // PLAYING
            speed = (speed + dt * 0.0085f).coerceAtMost(1.22f)
            roadOffset = (roadOffset + speed * dt * 2.4f) % 1f
            distanceMeters += speed * dt * 24f
            score = distanceMeters.toInt() + coinsCollected * 25
            runAnimPhase += dt * (10f + speed * 8f)

            val laneDiff = targetLane - visualLane
            visualLane += laneDiff * min(1f, dt * 26f)

            if (jumpY > 0f || jumpVelocity > 0f) {
                jumpY += jumpVelocity * dt
                jumpVelocity -= 7.8f * dt
                if (jumpY <= 0f) {
                    jumpY = 0f
                    jumpVelocity = 0f
                }
            }

            if (slideTimer > 0f) {
                slideTimer = max(0f, slideTimer - dt)
            }

            spawnTimer -= dt
            if (spawnTimer <= 0f) {
                spawnWave()
                spawnTimer = (1.18f / (speed / 0.58f)).coerceIn(0.58f, 1.25f)
            }

            val obsIter = obstacles.iterator()
            while (obsIter.hasNext()) {
                val obs = obsIter.next()
                obs.z -= speed * dt

                if (obs.z in 0.055f..0.135f && abs(visualLane - obs.lane) < 0.44f) {
                    val avoided = when (obs.type) {
                        ObstacleType.LOW_BARRIER -> jumpY > 0.22f
                        ObstacleType.HIGH_BEAM -> slideTimer > 0f
                        ObstacleType.FULL_PILLAR -> false
                    }
                    if (!avoided) {
                        onCrash()
                        return
                    }
                }

                if (obs.z < -0.08f) {
                    obsIter.remove()
                }
            }

            val coinIter = coins.iterator()
            while (coinIter.hasNext()) {
                val c = coinIter.next()
                c.z -= speed * dt
                if (!c.collected && c.z in 0.04f..0.15f && abs(visualLane - c.lane) < 0.52f) {
                    val heightOk = if (c.yOffset > 0.15f) jumpY > 0.12f else jumpY < 0.48f
                    if (heightOk) {
                        c.collected = true
                        coinsCollected++
                        sound.playCoin()
                        spawnBurst(
                            lastW * 0.5f + (visualLane - 1f) * lastW * 0.17f,
                            lastH * 0.78f - jumpY * lastH * 0.22f,
                            Color.rgb(255, 215, 0),
                            8
                        )
                    }
                }
                if (c.z < -0.05f || c.collected) {
                    coinIter.remove()
                }
            }

            updateParticles(dt)
        }
    }

    private fun spawnWave() {
        val pattern = Random.nextInt(100)
        when {
            pattern < 34 -> {
                val lane = Random.nextInt(3)
                obstacles.add(Obstacle(lane, 1.05f, ObstacleType.LOW_BARRIER))
                coins.add(Coin(lane, 1.05f, yOffset = 0.28f))
                val safeLane = (lane + 1 + Random.nextInt(2)) % 3
                for (i in 0..2) coins.add(Coin(safeLane, 1.02f + i * 0.06f))
            }
            pattern < 64 -> {
                val lane = Random.nextInt(3)
                obstacles.add(Obstacle(lane, 1.05f, ObstacleType.HIGH_BEAM))
                for (i in 0..2) coins.add(Coin(lane, 1.00f + i * 0.055f))
            }
            pattern < 86 -> {
                val safeLane = Random.nextInt(3)
                for (l in 0..2) {
                    if (l != safeLane) {
                        obstacles.add(Obstacle(l, 1.05f, ObstacleType.FULL_PILLAR))
                    }
                }
                for (i in 0..3) coins.add(Coin(safeLane, 0.98f + i * 0.055f))
            }
            else -> {
                val type = if (Random.nextBoolean()) ObstacleType.LOW_BARRIER else ObstacleType.HIGH_BEAM
                for (l in 0..2) obstacles.add(Obstacle(l, 1.05f, type))
                val bonusLane = Random.nextInt(3)
                coins.add(Coin(bonusLane, 1.05f, yOffset = if (type == ObstacleType.LOW_BARRIER) 0.30f else 0f))
            }
        }
    }

    private fun onCrash() {
        gameState = GameState.GAME_OVER
        menuSelectedIndex = 0
        stateLockTimer = 0.85f
        startProgress = 0f
        screenShake = 1f
        sound.stopMusic()
        sound.playCrash()
        if (score > bestScore) {
            bestScore = score
            prefs.edit().putInt("best_score", bestScore).apply()
        }
        spawnBurst(
            lastW * 0.5f + (visualLane - 1f) * lastW * 0.17f,
            lastH * 0.78f,
            Color.rgb(255, 90, 40),
            20
        )
    }

    private fun spawnBurst(x: Float, y: Float, color: Int, count: Int) {
        for (i in 0 until count) {
            val angle = Random.nextFloat() * (Math.PI * 2.0)
            val spd = 100f + Random.nextFloat() * 260f
            particles.add(
                Particle(
                    x = x,
                    y = y,
                    vx = (cos(angle) * spd).toFloat(),
                    vy = (sin(angle) * spd - 70f).toFloat(),
                    life = 0.5f + Random.nextFloat() * 0.3f,
                    color = color,
                    size = 5f + Random.nextFloat() * 7f
                )
            )
        }
    }

    private fun updateParticles(dt: Float) {
        val it = particles.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.vy += 380f * dt
            p.life -= dt
            if (p.life <= 0f) it.remove()
        }
    }

    private fun projectDepth(z: Float): Float {
        val clamped = z.coerceIn(0f, 1.2f)
        return 1f / (1f + clamped * 5.2f)
    }

    private fun roadY(z: Float, h: Float): Float {
        val horizonY = h * 0.33f
        val p = projectDepth(z)
        val pMin = projectDepth(1.05f)
        val norm = ((p - pMin) / (1f - pMin)).coerceIn(0f, 1.25f)
        return horizonY + norm * (h - horizonY)
    }

    private fun roadHalfWidth(z: Float, w: Float): Float {
        val p = projectDepth(z)
        return w * (0.045f + p * 0.36f)
    }

    private fun laneCenterX(laneFloat: Float, z: Float, w: Float): Float {
        val halfW = roadHalfWidth(z, w)
        val laneWidth = (halfW * 2f) / 3f
        return w * 0.5f + (laneFloat - 1f) * laneWidth
    }

    private fun drawFrame(canvas: Canvas) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (w.toInt() != lastW || h.toInt() != lastH) {
            lastW = w.toInt()
            lastH = h.toInt()
            skyGradient = LinearGradient(
                0f, 0f, 0f, h * 0.38f,
                intArrayOf(Color.rgb(18, 12, 42), Color.rgb(66, 26, 78), Color.rgb(212, 92, 52)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        canvas.save()
        if (screenShake > 0f) {
            val mag = screenShake * 14f
            canvas.translate((Random.nextFloat() * 2f - 1f) * mag, (Random.nextFloat() * 2f - 1f) * mag)
        }

        drawBackdrop(canvas, w, h)
        drawRoad(canvas, w, h)

        if (gameState == GameState.CALIBRATING) {
            drawCalibrationOverlay(canvas, w, h)
            canvas.restore()
            return
        }

        synchronized(lock) {
            coins.sortByDescending { it.z }
            obstacles.sortByDescending { it.z }

            for (i in coins.indices) {
                val c = coins[i]
                if (c.z in 0.01f..1.05f) drawCoin(canvas, c, w, h)
            }
            for (i in obstacles.indices) {
                val o = obstacles[i]
                if (o.z in 0.01f..1.05f) drawObstacle(canvas, o, w, h)
            }

            drawRunner(canvas, w, h)
            drawParticles(canvas)
        }

        drawHud(canvas, w, h)
        drawCameraBox(canvas, w, h)

        if (toastTimer > 0f && toastMsg.isNotEmpty()) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = h * 0.044f
            textPaint.color = Color.rgb(120, 255, 175)
            canvas.drawText(toastMsg, w * 0.5f, h * 0.12f, textPaint)
        }

        if (gameState == GameState.MENU) {
            drawMenuOverlay(canvas, w, h)
        } else if (gameState == GameState.GAME_OVER) {
            drawGameOverOverlay(canvas, w, h)
        }

        canvas.restore()
    }

    private fun drawCalibrationOverlay(canvas: Canvas, w: Float, h: Float) {
        val snap = trackSnapshot

        paint.color = Color.argb(220, 10, 14, 26)
        canvas.drawRect(0f, 0f, w, h, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(255, 215, 65)
        textPaint.textSize = h * 0.066f
        canvas.drawText("KIYAFET RENGI & HAREKET KALIBRASYONU", w * 0.5f, h * 0.10f, textPaint)

        // Sol: BUYUK canli kamera kutusu
        val camLeft = w * 0.04f
        val camTop = h * 0.16f
        val camW = w * 0.44f
        val camH = h * 0.68f

        paint.color = Color.rgb(16, 22, 36)
        rectF.set(camLeft, camTop, camLeft + camW, camTop + camH)
        canvas.drawRoundRect(rectF, 16f, 16f, paint)

        val bmp = previewProvider?.invoke()
        if (bmp != null && !bmp.isRecycled) {
            rectF.set(camLeft + 4f, camTop + 4f, camLeft + camW - 4f, camTop + camH - 4f)
            canvas.drawBitmap(bmp, null, rectF, bitmapPaint)
        }

        if (calibrationWizard.isColorSamplingStep()) {
            // Adim 1: Gogus ornekleme sari hedef kutusu
            val bx1 = camLeft + TurboColorTracker.BOX_LEFT * camW
            val bx2 = camLeft + TurboColorTracker.BOX_RIGHT * camW
            val by1 = camTop + TurboColorTracker.BOX_TOP * camH
            val by2 = camTop + TurboColorTracker.BOX_BOTTOM * camH

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 5f
            paint.color = Color.rgb(255, 230, 50)
            rectF.set(bx1, by1, bx2, by2)
            canvas.drawRoundRect(rectF, 10f, 10f, paint)
            paint.style = Paint.Style.FILL
        } else {
            // Adim 2-5: Merkez cizgileri + kilitlenen kiyafet sari noktasi
            paint.strokeWidth = 2.5f
            paint.color = Color.argb(170, 255, 255, 255)
            val midX = camLeft + calibrationWizard.calNeutralX * camW
            canvas.drawLine(midX, camTop + 6f, midX, camTop + camH - 6f, paint)

            paint.color = Color.argb(180, 80, 240, 255)
            val midY = camTop + calibrationWizard.calBaseY * camH
            canvas.drawLine(camLeft + 6f, midY, camLeft + camW - 6f, midY, paint)

            if (snap.locked) {
                val dotX = camLeft + snap.playerX.coerceIn(0.04f, 0.96f) * camW
                val dotY = camTop + snap.playerY.coerceIn(0.04f, 0.96f) * camH
                paint.color = Color.rgb(255, 235, 50)
                canvas.drawCircle(dotX, dotY, 11f, paint)
            }
        }

        // Kamera cercevesi
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        paint.color = if (calibrationWizard.isColorSamplingStep() || snap.locked) Color.rgb(65, 245, 150) else Color.rgb(255, 150, 50)
        rectF.set(camLeft, camTop, camLeft + camW, camTop + camH)
        canvas.drawRoundRect(rectF, 16f, 16f, paint)
        paint.style = Paint.Style.FILL

        // Sag: Talimat paneli
        val panelLeft = w * 0.52f
        val panelW = w * 0.44f
        val panelCx = panelLeft + panelW * 0.5f

        paint.color = Color.argb(215, 20, 30, 48)
        rectF.set(panelLeft, camTop, panelLeft + panelW, camTop + camH)
        canvas.drawRoundRect(rectF, 18f, 18f, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(110, 235, 255)
        textPaint.textSize = h * 0.045f
        canvas.drawText(calibrationWizard.stepTitle(), panelCx, camTop + camH * 0.14f, textPaint)

        // Secilen / algilanan renk kutusu (swatch)
        val swatchColor = if (calibrationWizard.isColorSamplingStep()) snap.sampleRgb else calibrationWizard.lockedRgb
        paint.color = swatchColor
        rectF.set(panelCx - 42f, camTop + camH * 0.20f, panelCx + 42f, camTop + camH * 0.34f)
        canvas.drawRoundRect(rectF, 12f, 12f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.WHITE
        canvas.drawRoundRect(rectF, 12f, 12f, paint)
        paint.style = Paint.Style.FILL

        val bigIcon = when (calibrationWizard.step) {
            CalibrationStep.COLOR_AND_CENTER -> "RENK ORNEKLENIYOR"
            CalibrationStep.LEFT -> "◀◀ SOLA ADIM"
            CalibrationStep.RIGHT -> "SAGA ADIM ▶▶"
            CalibrationStep.JUMP -> "▲▲ ZIPLA ▲▲"
            CalibrationStep.DUCK -> "▼▼ EGIL ▼▼"
            CalibrationStep.COMPLETE -> "✓ HAZIR!"
        }
        textPaint.color = Color.rgb(255, 225, 70)
        textPaint.textSize = h * 0.054f
        canvas.drawText(bigIcon, panelCx, camTop + camH * 0.47f, textPaint)

        textPaint.color = if (calibrationWizard.waitingForReturn) Color.rgb(255, 210, 90) else Color.WHITE
        textPaint.textSize = h * 0.034f
        canvas.drawText(calibrationWizard.liveHint, panelCx, camTop + camH * 0.58f, textPaint)

        if (!calibrationWizard.isColorSamplingStep() && calibrationWizard.step != CalibrationStep.COMPLETE) {
            val dotR = h * 0.038f
            val spacing = panelW * 0.22f
            val cyDots = camTop + camH * 0.76f
            for (i in 0 until CalibrationWizard.REQUIRED_REPS) {
                val dx = panelCx + (i - 1) * spacing
                val done = i < calibrationWizard.currentRep
                paint.color = if (done) Color.rgb(55, 230, 125) else Color.rgb(50, 66, 92)
                canvas.drawCircle(dx, cyDots, dotR, paint)

                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3.5f
                paint.color = Color.WHITE
                canvas.drawCircle(dx, cyDots, dotR, paint)
                paint.style = Paint.Style.FILL

                textPaint.color = Color.WHITE
                textPaint.textSize = h * 0.036f
                canvas.drawText(if (done) "✓" else "${i + 1}", dx, cyDots + h * 0.012f, textPaint)
            }
        } else {
            val barW = panelW * 0.80f
            val barH = h * 0.055f
            val barLeft = panelCx - barW * 0.5f
            val barTop = camTop + camH * 0.72f

            paint.color = Color.rgb(42, 56, 80)
            rectF.set(barLeft, barTop, barLeft + barW, barTop + barH)
            canvas.drawRoundRect(rectF, 14f, 14f, paint)

            val p = calibrationWizard.stepProgress.coerceIn(0f, 1f)
            if (p > 0f) {
                paint.color = Color.rgb(55, 230, 125)
                rectF.set(barLeft, barTop, barLeft + barW * p, barTop + barH)
                canvas.drawRoundRect(rectF, 14f, 14f, paint)
            }
        }

        textPaint.color = Color.rgb(175, 195, 220)
        textPaint.textSize = h * 0.026f
        canvas.drawText("Kumanda OK: Adimi Gec   •   GERI: Menuye Don", w * 0.5f, h * 0.93f, textPaint)
    }

    private fun drawBackdrop(canvas: Canvas, w: Float, h: Float) {
        val horizonY = h * 0.33f

        paint.shader = skyGradient
        canvas.drawRect(0f, 0f, w, horizonY + 8f, paint)
        paint.shader = null

        paint.color = Color.argb(220, 255, 200, 95)
        canvas.drawCircle(w * 0.5f, horizonY * 0.72f, h * 0.095f, paint)
        paint.color = Color.argb(60, 255, 160, 60)
        canvas.drawCircle(w * 0.5f, horizonY * 0.72f, h * 0.145f, paint)

        paint.color = Color.rgb(34, 18, 46)
        val templeW = w * 0.18f
        canvas.drawRect(w * 0.5f - templeW * 0.5f, horizonY - h * 0.08f, w * 0.5f + templeW * 0.5f, horizonY, paint)
        canvas.drawRect(w * 0.5f - templeW * 0.34f, horizonY - h * 0.14f, w * 0.5f + templeW * 0.34f, horizonY - h * 0.08f, paint)
        canvas.drawRect(w * 0.5f - templeW * 0.18f, horizonY - h * 0.19f, w * 0.5f + templeW * 0.18f, horizonY - h * 0.14f, paint)

        paint.color = Color.rgb(20, 42, 34)
        canvas.drawRect(0f, horizonY, w, h, paint)
    }

    private fun drawRoad(canvas: Canvas, w: Float, h: Float) {
        val horizonY = h * 0.33f
        val topHalf = roadHalfWidth(1.05f, w)
        val botHalf = roadHalfWidth(0f, w)

        roadPath.reset()
        roadPath.moveTo(w * 0.5f - topHalf, horizonY)
        roadPath.lineTo(w * 0.5f + topHalf, horizonY)
        roadPath.lineTo(w * 0.5f + botHalf, h)
        roadPath.lineTo(w * 0.5f - botHalf, h)
        roadPath.close()
        paint.color = Color.rgb(74, 68, 62)
        canvas.drawPath(roadPath, paint)

        val segments = 12
        for (i in 0 until segments) {
            val z1 = ((i.toFloat() - roadOffset) / segments).coerceIn(0f, 1.05f)
            val z2 = (((i + 1).toFloat() - roadOffset) / segments).coerceIn(0f, 1.05f)
            if (z2 <= z1) continue

            val y1 = roadY(z1, h)
            val y2 = roadY(z2, h)
            val hw1 = roadHalfWidth(z1, w)
            val hw2 = roadHalfWidth(z2, w)

            if (i % 2 == 0) {
                roadPath.reset()
                roadPath.moveTo(w * 0.5f - hw2, y2)
                roadPath.lineTo(w * 0.5f + hw2, y2)
                roadPath.lineTo(w * 0.5f + hw1, y1)
                roadPath.lineTo(w * 0.5f - hw1, y1)
                roadPath.close()
                paint.color = Color.rgb(88, 80, 72)
                canvas.drawPath(roadPath, paint)
            }

            paint.color = if (i % 2 == 0) Color.rgb(176, 134, 72) else Color.rgb(122, 92, 54)
            paint.strokeWidth = max(2.5f, hw1 * 0.08f)
            canvas.drawLine(w * 0.5f - hw2, y2, w * 0.5f - hw1, y1, paint)
            canvas.drawLine(w * 0.5f + hw2, y2, w * 0.5f + hw1, y1, paint)

            if (i % 3 == 0 && z1 > 0.02f) {
                val pScale = projectDepth(z1)
                val pW = w * 0.028f * pScale
                val pH = h * 0.24f * pScale
                for (side in intArrayOf(-1, 1)) {
                    val px = w * 0.5f + side * (hw1 + pW * 1.4f)
                    paint.color = Color.rgb(60, 52, 48)
                    canvas.drawRect(px - pW * 0.5f, y1 - pH, px + pW * 0.5f, y1, paint)
                    paint.color = Color.rgb(255, 165, 30)
                    canvas.drawCircle(px, y1 - pH - pW * 0.4f, pW * 0.65f, paint)
                    paint.color = Color.rgb(255, 235, 130)
                    canvas.drawCircle(px, y1 - pH - pW * 0.4f, pW * 0.32f, paint)
                }
            }
        }

        paint.color = Color.argb(145, 255, 215, 130)
        paint.strokeWidth = 3f
        for (div in floatArrayOf(-1f / 3f, 1f / 3f)) {
            canvas.drawLine(
                w * 0.5f + topHalf * div, horizonY,
                w * 0.5f + botHalf * div, h,
                paint
            )
        }
    }

    private fun drawObstacle(canvas: Canvas, obs: Obstacle, w: Float, h: Float) {
        val y = roadY(obs.z, h)
        val cx = laneCenterX(obs.lane.toFloat(), obs.z, w)
        val laneW = (roadHalfWidth(obs.z, w) * 2f) / 3f
        val p = projectDepth(obs.z)

        when (obs.type) {
            ObstacleType.LOW_BARRIER -> {
                val bw = laneW * 0.82f
                val bh = h * 0.14f * p
                paint.color = Color.rgb(215, 58, 42)
                rectF.set(cx - bw * 0.5f, y - bh, cx + bw * 0.5f, y)
                canvas.drawRoundRect(rectF, 8f * p, 8f * p, paint)

                paint.color = Color.rgb(255, 195, 55)
                canvas.drawRect(cx - bw * 0.46f, y - bh, cx + bw * 0.46f, y - bh * 0.72f, paint)

                if (obs.z < 0.65f) {
                    textPaint.textSize = max(12f, 26f * p)
                    textPaint.textAlign = Paint.Align.CENTER
                    textPaint.color = Color.WHITE
                    canvas.drawText("ZIPLA", cx, y - bh * 0.25f, textPaint)
                }
            }

            ObstacleType.HIGH_BEAM -> {
                val bw = laneW * 0.92f
                val totalH = h * 0.34f * p
                val beamThick = h * 0.13f * p
                val postW = bw * 0.12f

                paint.color = Color.rgb(92, 62, 118)
                canvas.drawRect(cx - bw * 0.5f, y - totalH, cx - bw * 0.5f + postW, y, paint)
                canvas.drawRect(cx + bw * 0.5f - postW, y - totalH, cx + bw * 0.5f, y, paint)

                paint.color = Color.rgb(142, 46, 205)
                rectF.set(cx - bw * 0.52f, y - totalH, cx + bw * 0.52f, y - totalH + beamThick)
                canvas.drawRoundRect(rectF, 7f * p, 7f * p, paint)

                paint.color = Color.rgb(110, 235, 255)
                canvas.drawRect(cx - bw * 0.46f, y - totalH + beamThick * 0.78f, cx + bw * 0.46f, y - totalH + beamThick, paint)

                if (obs.z < 0.65f) {
                    textPaint.textSize = max(12f, 26f * p)
                    textPaint.textAlign = Paint.Align.CENTER
                    textPaint.color = Color.WHITE
                    canvas.drawText("EGIL", cx, y - totalH + beamThick * 0.65f, textPaint)
                }
            }

            ObstacleType.FULL_PILLAR -> {
                val bw = laneW * 0.78f
                val bh = h * 0.42f * p
                paint.color = Color.rgb(112, 96, 86)
                rectF.set(cx - bw * 0.5f, y - bh, cx + bw * 0.5f, y)
                canvas.drawRoundRect(rectF, 10f * p, 10f * p, paint)

                paint.color = Color.rgb(78, 66, 58)
                canvas.drawRect(cx + bw * 0.1f, y - bh, cx + bw * 0.5f, y, paint)
                paint.color = Color.rgb(255, 85, 65)
                canvas.drawRect(cx - bw * 0.35f, y - bh * 0.7f, cx + bw * 0.35f, y - bh * 0.55f, paint)
            }
        }
    }

    private fun drawCoin(canvas: Canvas, c: Coin, w: Float, h: Float) {
        val y = roadY(c.z, h)
        val cx = laneCenterX(c.lane.toFloat(), c.z, w)
        val p = projectDepth(c.z)
        val radius = max(4f, h * 0.042f * p)
        val lift = (0.06f + c.yOffset) * h * p
        val spinWidth = max(0.28f, abs(cos(runAnimPhase * 0.8f + c.z * 8f)))

        paint.color = Color.rgb(255, 208, 25)
        rectF.set(cx - radius * spinWidth, y - lift - radius, cx + radius * spinWidth, y - lift + radius)
        canvas.drawOval(rectF, paint)

        paint.color = Color.rgb(255, 248, 165)
        rectF.set(cx - radius * spinWidth * 0.55f, y - lift - radius * 0.55f, cx + radius * spinWidth * 0.55f, y - lift + radius * 0.55f)
        canvas.drawOval(rectF, paint)
    }

    private fun drawRunner(canvas: Canvas, w: Float, h: Float) {
        val playerZ = 0.095f
        val groundY = roadY(playerZ, h)
        val cx = laneCenterX(visualLane, playerZ, w)
        val scale = h / 720f
        val liftPx = jumpY * h * 0.36f
        val isSliding = slideTimer > 0f && jumpY <= 0.05f

        val shadowScale = (1f - jumpY * 0.65f).coerceIn(0.35f, 1f)
        paint.color = Color.argb(125, 0, 0, 0)
        rectF.set(cx - 46f * scale * shadowScale, groundY - 12f * scale, cx + 46f * scale * shadowScale, groundY + 12f * scale)
        canvas.drawOval(rectF, paint)

        val baseY = groundY - liftPx
        val stride = sin(runAnimPhase) * 20f * scale

        if (isSliding) {
            paint.color = Color.rgb(36, 182, 255)
            rectF.set(cx - 42f * scale, baseY - 52f * scale, cx + 42f * scale, baseY - 12f * scale)
            canvas.drawRoundRect(rectF, 18f * scale, 18f * scale, paint)

            paint.color = Color.rgb(255, 212, 168)
            canvas.drawCircle(cx, baseY - 64f * scale, 18f * scale, paint)

            paint.color = Color.argb(180, 140, 240, 255)
            paint.strokeWidth = 4f * scale
            canvas.drawLine(cx - 55f * scale, baseY - 22f * scale, cx - 22f * scale, baseY - 22f * scale, paint)
            canvas.drawLine(cx + 22f * scale, baseY - 22f * scale, cx + 55f * scale, baseY - 22f * scale, paint)
        } else {
            paint.color = Color.rgb(34, 48, 84)
            paint.strokeWidth = 14f * scale
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(cx - 14f * scale, baseY - 58f * scale, cx - 18f * scale, baseY - 10f * scale + stride * 0.6f, paint)
            canvas.drawLine(cx + 14f * scale, baseY - 58f * scale, cx + 18f * scale, baseY - 10f * scale - stride * 0.6f, paint)

            paint.color = Color.rgb(28, 195, 255)
            rectF.set(cx - 28f * scale, baseY - 128f * scale, cx + 28f * scale, baseY - 54f * scale)
            canvas.drawRoundRect(rectF, 16f * scale, 16f * scale, paint)

            paint.color = Color.rgb(255, 220, 60)
            canvas.drawRect(cx - 7f * scale, baseY - 122f * scale, cx + 7f * scale, baseY - 60f * scale, paint)

            paint.color = Color.rgb(255, 212, 168)
            paint.strokeWidth = 11f * scale
            canvas.drawLine(cx - 28f * scale, baseY - 115f * scale, cx - 42f * scale, baseY - 76f * scale - stride * 0.5f, paint)
            canvas.drawLine(cx + 28f * scale, baseY - 115f * scale, cx + 42f * scale, baseY - 76f * scale + stride * 0.5f, paint)

            paint.color = Color.rgb(255, 212, 168)
            canvas.drawCircle(cx, baseY - 150f * scale, 21f * scale, paint)
            paint.color = Color.rgb(235, 55, 65)
            canvas.drawRect(cx - 21f * scale, baseY - 160f * scale, cx + 21f * scale, baseY - 150f * scale, paint)
        }
    }

    private fun drawParticles(canvas: Canvas) {
        for (i in particles.indices) {
            val p = particles[i]
            paint.color = p.color
            paint.alpha = (p.life.coerceIn(0f, 1f) * 255).toInt()
            canvas.drawCircle(p.x, p.y, p.size, paint)
        }
        paint.alpha = 255
    }

    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        val pad = w * 0.02f

        paint.color = Color.argb(165, 12, 14, 24)
        rectF.set(pad, pad, pad + w * 0.36f, pad + h * 0.19f)
        canvas.drawRoundRect(rectF, 14f, 14f, paint)

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.046f
        canvas.drawText("SKOR: $score", pad + 14f, pad + h * 0.060f, textPaint)

        textPaint.color = Color.rgb(255, 215, 50)
        textPaint.textSize = h * 0.034f
        canvas.drawText("ALTIN: $coinsCollected   REKOR: $bestScore", pad + 14f, pad + h * 0.112f, textPaint)

        // Secili renk noktacigi + hiz bilgisi
        if (currentProfile.hasColor) {
            paint.color = currentProfile.targetRgb
            canvas.drawCircle(pad + 22f, pad + h * 0.150f, 8f, paint)
        }

        textPaint.color = Color.rgb(110, 255, 190)
        textPaint.textSize = h * 0.023f
        val snap = trackSnapshot
        val info = if (cameraNotice.isNotEmpty()) {
            "v6 RENK • $cameraNotice"
        } else {
            "v6 RENK • ${snap.processMs}ms • ${cameraFps}fps $cameraResLabel"
        }
        canvas.drawText(info, pad + (if (currentProfile.hasColor) 38f else 14f), pad + h * 0.158f, textPaint)
    }

    private fun drawCameraBox(canvas: Canvas, w: Float, h: Float) {
        val snap = trackSnapshot
        val boxW = w * 0.22f
        val boxH = h * 0.30f
        val left = w - boxW - w * 0.02f
        val top = w * 0.02f
        val videoH = boxH * 0.78f

        paint.color = Color.argb(210, 10, 16, 28)
        rectF.set(left, top, left + boxW, top + boxH)
        canvas.drawRoundRect(rectF, 14f, 14f, paint)

        val bmp = previewProvider?.invoke()
        if (bmp != null && !bmp.isRecycled) {
            rectF.set(left + 3f, top + 3f, left + boxW - 3f, top + videoH)
            canvas.drawBitmap(bmp, null, rectF, bitmapPaint)
        }

        // Sol / Sag serit cizgileri
        paint.strokeWidth = 1.5f
        paint.color = Color.argb(130, 255, 255, 255)
        val leftDiv = left + (snap.neutralX - snap.leftEnterOffset).coerceIn(0.08f, 0.48f) * boxW
        val rightDiv = left + (snap.neutralX + snap.rightEnterOffset).coerceIn(0.52f, 0.92f) * boxW
        canvas.drawLine(leftDiv, top + 4f, leftDiv, top + videoH, paint)
        canvas.drawLine(rightDiv, top + 4f, rightDiv, top + videoH, paint)

        // Ziplama (yesil) ve Egilme (mor) cizgileri
        paint.color = Color.argb(165, 80, 255, 140)
        val jumpLineY = top + (snap.baseCenterY - snap.jumpDeltaY).coerceIn(0.05f, 0.85f) * videoH
        canvas.drawLine(left + 4f, jumpLineY, left + boxW - 4f, jumpLineY, paint)

        paint.color = Color.argb(165, 220, 110, 255)
        val duckLineY = top + (snap.baseCenterY + snap.duckDeltaY).coerceIn(0.15f, 0.95f) * videoH
        canvas.drawLine(left + 4f, duckLineY, left + boxW - 4f, duckLineY, paint)

        // Kilitli kiyafet merkezi (sari daire)
        if (snap.locked) {
            val dotX = left + snap.playerX.coerceIn(0.05f, 0.95f) * boxW
            val dotY = top + snap.playerY.coerceIn(0.05f, 0.95f) * videoH
            paint.color = Color.rgb(255, 235, 50)
            canvas.drawCircle(dotX, dotY, 6f, paint)
        }

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = if (snap.locked) Color.rgb(65, 245, 150) else Color.rgb(255, 155, 55)
        rectF.set(left, top, left + boxW, top + boxH)
        canvas.drawRoundRect(rectF, 14f, 14f, paint)
        paint.style = Paint.Style.FILL

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = h * 0.025f
        textPaint.color = if (snap.locked) Color.rgb(120, 255, 170) else Color.rgb(255, 190, 95)
        canvas.drawText(snap.statusLabel, left + boxW * 0.5f, top + boxH - 10f, textPaint)
    }

    private fun drawMenuOverlay(canvas: Canvas, w: Float, h: Float) {
        paint.color = Color.argb(145, 10, 10, 22)
        canvas.drawRect(0f, 0f, w, h, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(255, 215, 65)
        textPaint.textSize = h * 0.090f
        canvas.drawText("MOTION TEMPLE v6 RENK", w * 0.5f, h * 0.25f, textPaint)

        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.034f
        val sub = if (currentProfile.hasColor) {
            "Kiyafet rengin kayitli! Zipla veya OK tusuna bas"
        } else {
            "Parlak tek renk bir kiyafet giy ve once rengini tanit!"
        }
        canvas.drawText(sub, w * 0.5f, h * 0.34f, textPaint)

        val playLabel = if (currentProfile.hasColor) "OYUNA BASLA (KAYITLI RENK)" else "DIREKT OYNA"
        val calLabel = if (currentProfile.hasColor) "KIYAFET RENGI & HAREKETI YENIDEN TANIT" else "KIYAFET RENGINI TANIT (ONERILEN)"

        drawSelectableButton(canvas, w, h, h * 0.44f, playLabel, selected = (menuSelectedIndex == 0))
        drawSelectableButton(canvas, w, h, h * 0.62f, calLabel, selected = (menuSelectedIndex == 1))

        textPaint.color = Color.rgb(190, 215, 235)
        textPaint.textSize = h * 0.027f
        canvas.drawText("Kumanda YUKARI/ASAGI: Sec  •  OK (veya Zipla): Baslat", w * 0.5f, h * 0.84f, textPaint)
    }

    private fun drawGameOverOverlay(canvas: Canvas, w: Float, h: Float) {
        paint.color = Color.argb(170, 20, 8, 16)
        canvas.drawRect(0f, 0f, w, h, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(255, 95, 75)
        textPaint.textSize = h * 0.085f
        canvas.drawText("OYUN BITTI!", w * 0.5f, h * 0.22f, textPaint)

        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.046f
        canvas.drawText("SKOR: $score   •   ALTIN: $coinsCollected   •   REKOR: $bestScore", w * 0.5f, h * 0.32f, textPaint)

        drawSelectableButton(canvas, w, h, h * 0.44f, "TEKRAR OYNA", selected = (menuSelectedIndex == 0))
        drawSelectableButton(canvas, w, h, h * 0.62f, "KIYAFET RENGINI YENIDEN TANIT", selected = (menuSelectedIndex == 1))

        textPaint.color = Color.rgb(190, 215, 235)
        textPaint.textSize = h * 0.027f
        canvas.drawText("Tekrar baslamak icin ZIPLA veya OK tusuna bas", w * 0.5f, h * 0.84f, textPaint)
    }

    private fun drawSelectableButton(canvas: Canvas, w: Float, h: Float, top: Float, label: String, selected: Boolean) {
        val btnW = w * 0.62f
        val btnH = h * 0.13f
        val left = (w - btnW) * 0.5f

        paint.color = if (selected) Color.argb(230, 28, 58, 92) else Color.argb(180, 22, 28, 44)
        rectF.set(left, top, left + btnW, top + btnH)
        canvas.drawRoundRect(rectF, 20f, 20f, paint)

        if (selected && startProgress > 0f) {
            paint.color = Color.rgb(46, 215, 115)
            rectF.set(left, top, left + btnW * startProgress.coerceIn(0f, 1f), top + btnH)
            canvas.drawRoundRect(rectF, 20f, 20f, paint)
        }

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (selected) 4.5f else 2f
        paint.color = if (selected) Color.rgb(95, 245, 175) else Color.argb(120, 160, 180, 200)
        rectF.set(left, top, left + btnW, top + btnH)
        canvas.drawRoundRect(rectF, 20f, 20f, paint)
        paint.style = Paint.Style.FILL

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = if (selected) Color.WHITE else Color.rgb(190, 205, 220)
        textPaint.textSize = h * 0.035f
        val prefix = if (selected) "▶ " else ""
        canvas.drawText("$prefix$label", w * 0.5f, top + btnH * 0.62f, textPaint)
    }
}
