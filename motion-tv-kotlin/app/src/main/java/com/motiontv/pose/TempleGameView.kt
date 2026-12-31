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
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

enum class GameState { MENU, PLAYING, GAME_OVER }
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
    private val onRequestRecalibrate: () -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    @Volatile
    private var running = false
    private var gameThread: Thread? = null

    private val prefs = context.getSharedPreferences("motion_temple_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var gameState = GameState.MENU
    @Volatile
    private var poseSnapshot = PoseSnapshot()
    @Volatile
    var previewBitmap: Bitmap? = null
    @Volatile
    var cameraNotice: String = "Kamera baslatiliyor..."
    @Volatile
    var cameraFps: Int = 0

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

    // Kumandasiz baslatma (El kaldirinca hizli, sadece durunca 3 sn otomatik baslat)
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
        holder.addCallback(this)
        isFocusable = true
        keepScreenOn = true
    }

    fun onConfirmAction() {
        if (gameState == GameState.PLAYING) {
            onRequestRecalibrate()
            showToast("Merkez sifirlandi!")
        } else {
            startOrRestartGame()
        }
    }

    fun showToast(msg: String) {
        synchronized(lock) {
            toastMsg = msg
            toastTimer = 1.4f
        }
    }

    fun updatePose(snapshot: PoseSnapshot) {
        poseSnapshot = snapshot
        if (gameState == GameState.PLAYING && snapshot.detected) {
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
            if (jumpY <= 0.02f) {
                jumpVelocity = 2.65f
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
                jumpVelocity = -2.8f
            }
            sound.playSlide()
        }
    }

    fun startOrRestartGame() {
        synchronized(lock) {
            gameState = GameState.PLAYING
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
            onRequestRecalibrate()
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
                holder.lockCanvas()
            } catch (_: Exception) {
                null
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
            if (frameMs < 15L) {
                try {
                    Thread.sleep(15L - frameMs)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun update(dt: Float) {
        synchronized(lock) {
            val snap = poseSnapshot
            if (stateLockTimer > 0f) stateLockTimer -= dt
            if (screenShake > 0f) screenShake = max(0f, screenShake - dt * 2.5f)
            if (toastTimer > 0f) toastTimer = max(0f, toastTimer - dt)

            if (gameState == GameState.MENU || gameState == GameState.GAME_OVER) {
                roadOffset = (roadOffset + dt * 0.28f) % 1f
                if (stateLockTimer <= 0f && snap.detected) {
                    // El kaldirinca 0.6 saniyede aninda baslar; sadece kamerada durunca da 3 saniyede otomatik baslar
                    val fillRate = if (snap.handRaised) 1.65f else if (gameState == GameState.MENU) 0.34f else 0f
                    if (fillRate > 0f) {
                        startProgress += dt * fillRate
                        if (startProgress >= 1f) {
                            startOrRestartGame()
                        }
                    } else {
                        startProgress = max(0f, startProgress - dt * 1.4f)
                    }
                } else {
                    startProgress = max(0f, startProgress - dt * 1.6f)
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
            visualLane += laneDiff * min(1f, dt * 15f)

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
                        ObstacleType.LOW_BARRIER -> jumpY > 0.24f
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
                            10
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
        stateLockTimer = 0.9f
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
            26
        )
    }

    private fun spawnBurst(x: Float, y: Float, color: Int, count: Int) {
        for (i in 0 until count) {
            val angle = Random.nextFloat() * (Math.PI * 2.0)
            val spd = 120f + Random.nextFloat() * 340f
            particles.add(
                Particle(
                    x = x,
                    y = y,
                    vx = (cos(angle) * spd).toFloat(),
                    vy = (sin(angle) * spd - 90f).toFloat(),
                    life = 0.55f + Random.nextFloat() * 0.35f,
                    color = color,
                    size = 6f + Random.nextFloat() * 9f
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
            p.vy += 450f * dt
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
            val mag = screenShake * 18f
            canvas.translate((Random.nextFloat() * 2f - 1f) * mag, (Random.nextFloat() * 2f - 1f) * mag)
        }

        drawBackdrop(canvas, w, h)
        drawRoad(canvas, w, h)

        synchronized(lock) {
            val sortedObs = obstacles.sortedByDescending { it.z }
            val sortedCoins = coins.sortedByDescending { it.z }

            for (c in sortedCoins) {
                if (c.z in 0.01f..1.05f) drawCoin(canvas, c, w, h)
            }
            for (o in sortedObs) {
                if (o.z in 0.01f..1.05f) drawObstacle(canvas, o, w, h)
            }

            drawRunner(canvas, w, h)
            drawParticles(canvas)
        }

        drawHud(canvas, w, h)
        drawCameraAndPoseBox(canvas, w, h)

        if (toastTimer > 0f && toastMsg.isNotEmpty()) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = h * 0.042f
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

    private fun drawBackdrop(canvas: Canvas, w: Float, h: Float) {
        val horizonY = h * 0.33f

        paint.shader = skyGradient
        canvas.drawRect(0f, 0f, w, horizonY + 10f, paint)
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

        val segments = 14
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
            paint.strokeWidth = max(3f, hw1 * 0.08f)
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
        paint.strokeWidth = 4f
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
                canvas.drawRoundRect(rectF, 10f * p, 10f * p, paint)

                paint.color = Color.rgb(255, 195, 55)
                canvas.drawRect(cx - bw * 0.46f, y - bh, cx + bw * 0.46f, y - bh * 0.72f, paint)

                if (obs.z < 0.65f) {
                    textPaint.textSize = max(14f, 30f * p)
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
                canvas.drawRoundRect(rectF, 8f * p, 8f * p, paint)

                paint.color = Color.rgb(110, 235, 255)
                canvas.drawRect(cx - bw * 0.46f, y - totalH + beamThick * 0.78f, cx + bw * 0.46f, y - totalH + beamThick, paint)

                if (obs.z < 0.65f) {
                    textPaint.textSize = max(14f, 30f * p)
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
                canvas.drawRoundRect(rectF, 12f * p, 12f * p, paint)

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
        val radius = max(5f, h * 0.042f * p)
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
        for (p in particles) {
            paint.color = p.color
            paint.alpha = (p.life.coerceIn(0f, 1f) * 255).toInt()
            canvas.drawCircle(p.x, p.y, p.size, paint)
        }
        paint.alpha = 255
    }

    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        val pad = w * 0.022f

        paint.color = Color.argb(155, 12, 14, 24)
        rectF.set(pad, pad, pad + w * 0.29f, pad + h * 0.18f)
        canvas.drawRoundRect(rectF, 18f, 18f, paint)

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.045f
        canvas.drawText("SKOR: $score", pad + 18f, pad + h * 0.060f, textPaint)

        textPaint.color = Color.rgb(255, 215, 50)
        textPaint.textSize = h * 0.034f
        canvas.drawText("ALTIN: $coinsCollected   REKOR: $bestScore", pad + 18f, pad + h * 0.112f, textPaint)

        textPaint.color = Color.rgb(150, 230, 255)
        textPaint.textSize = h * 0.024f
        val statusLine = if (cameraNotice.isNotEmpty()) {
            "v3 • $cameraNotice"
        } else {
            "v3 • ${distanceMeters.toInt()}m • HIZ x${String.format(Locale.US, "%.1f", speed / 0.56f)} • ${cameraFps}fps"
        }
        canvas.drawText(statusLine, pad + 18f, pad + h * 0.155f, textPaint)
    }

    private fun drawCameraAndPoseBox(canvas: Canvas, w: Float, h: Float) {
        val snap = poseSnapshot
        val boxW = w * 0.20f
        val boxH = h * 0.27f
        val left = w - boxW - w * 0.022f
        val top = w * 0.022f
        val videoH = boxH * 0.78f

        // Kutu arka plani
        paint.color = Color.argb(200, 10, 16, 28)
        rectF.set(left, top, left + boxW, top + boxH)
        canvas.drawRoundRect(rectF, 16f, 16f, paint)

        // Canli kamera onizlemesi (aynalanmis)
        val bmp = previewBitmap
        if (bmp != null && !bmp.isRecycled) {
            canvas.save()
            rectF.set(left + 4f, top + 4f, left + boxW - 4f, top + videoH)
            canvas.clipRect(rectF)
            canvas.scale(-1f, 1f, left + boxW * 0.5f, top + videoH * 0.5f)
            canvas.drawBitmap(bmp, null, rectF, bitmapPaint)
            canvas.restore()
        }

        // Merkez referans cizgileri
        paint.color = Color.argb(90, 255, 255, 255)
        paint.strokeWidth = 2f
        val cxLine = left + snap.neutralX * boxW
        val cyLine = top + snap.neutralY * videoH
        canvas.drawLine(cxLine, top + 6f, cxLine, top + videoH, paint)
        canvas.drawLine(left + 6f, cyLine, left + boxW - 6f, cyLine, paint)

        // Iskelet cizimi (video ustunde)
        if (snap.detected && snap.points.size >= 22) {
            val pts = snap.points
            fun px(idx: Int) = left + pts[idx * 2].coerceIn(0.04f, 0.96f) * boxW
            fun py(idx: Int) = top + pts[idx * 2 + 1].coerceIn(0.04f, 0.96f) * videoH

            paint.color = Color.rgb(60, 255, 190)
            paint.strokeWidth = 4f
            val links = arrayOf(
                intArrayOf(1, 2), intArrayOf(1, 3), intArrayOf(3, 5),
                intArrayOf(2, 4), intArrayOf(4, 6), intArrayOf(1, 7),
                intArrayOf(2, 8), intArrayOf(7, 8), intArrayOf(7, 9), intArrayOf(8, 10)
            )
            for (l in links) {
                canvas.drawLine(px(l[0]), py(l[0]), px(l[1]), py(l[1]), paint)
            }
            paint.color = Color.rgb(255, 235, 70)
            for (i in 0 until 11) {
                canvas.drawCircle(px(i), py(i), if (i == 0) 6f else 4f, paint)
            }
        }

        // Cerceve
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3.5f
        paint.color = if (snap.detected) Color.rgb(65, 235, 140) else Color.rgb(255, 145, 50)
        rectF.set(left, top, left + boxW, top + boxH)
        canvas.drawRoundRect(rectF, 16f, 16f, paint)
        paint.style = Paint.Style.FILL

        // Alt durum etiketi
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = h * 0.025f
        textPaint.color = if (snap.detected) Color.rgb(120, 255, 165) else Color.rgb(255, 185, 95)
        canvas.drawText(snap.statusLabel, left + boxW * 0.5f, top + boxH - 12f, textPaint)
    }

    private fun drawMenuOverlay(canvas: Canvas, w: Float, h: Float) {
        paint.color = Color.argb(135, 10, 10, 22)
        canvas.drawRect(0f, 0f, w, h, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(255, 215, 65)
        textPaint.textSize = h * 0.10f
        canvas.drawText("MOTION TEMPLE TV", w * 0.5f, h * 0.30f, textPaint)

        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.038f
        canvas.drawText("Sola/Saga adim at  •  Ziplamak icin sicra  •  Egilmek icin comel", w * 0.5f, h * 0.42f, textPaint)

        val msg = if (poseSnapshot.detected) {
            "OYUN BASLIYOR... (EL KALDIR = ANINDA BASLA)"
        } else {
            "KAMERADA GORUN VEYA OK TUSUNA BAS"
        }
        drawStartProgressButton(canvas, w, h, msg, "Kumanda OK / Yön tuslari her zaman aktiftir")
    }

    private fun drawGameOverOverlay(canvas: Canvas, w: Float, h: Float) {
        paint.color = Color.argb(165, 20, 8, 16)
        canvas.drawRect(0f, 0f, w, h, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.rgb(255, 95, 75)
        textPaint.textSize = h * 0.092f
        canvas.drawText("OYUN BITTI!", w * 0.5f, h * 0.27f, textPaint)

        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.050f
        canvas.drawText("SKOR: $score   •   ALTIN: $coinsCollected", w * 0.5f, h * 0.39f, textPaint)

        textPaint.color = Color.rgb(255, 215, 65)
        textPaint.textSize = h * 0.036f
        canvas.drawText("EN IYI REKOR: $bestScore", w * 0.5f, h * 0.47f, textPaint)

        drawStartProgressButton(canvas, w, h, "TEKRAR ICIN ELINI KALDIR", "veya Kumanda OK tusuna bas")
    }

    private fun drawStartProgressButton(canvas: Canvas, w: Float, h: Float, mainMsg: String, subMsg: String) {
        val btnW = w * 0.62f
        val btnH = h * 0.14f
        val left = (w - btnW) * 0.5f
        val top = h * 0.58f

        paint.color = Color.argb(215, 26, 48, 72)
        rectF.set(left, top, left + btnW, top + btnH)
        canvas.drawRoundRect(rectF, 26f, 26f, paint)

        val progress = startProgress.coerceIn(0f, 1f)
        if (progress > 0f) {
            paint.color = Color.rgb(46, 210, 115)
            rectF.set(left, top, left + btnW * progress, top + btnH)
            canvas.drawRoundRect(rectF, 26f, 26f, paint)
        }

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        paint.color = Color.rgb(95, 240, 170)
        rectF.set(left, top, left + btnW, top + btnH)
        canvas.drawRoundRect(rectF, 26f, 26f, paint)
        paint.style = Paint.Style.FILL

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.WHITE
        textPaint.textSize = h * 0.038f
        canvas.drawText(mainMsg, w * 0.5f, top + btnH * 0.62f, textPaint)

        textPaint.color = Color.rgb(200, 220, 235)
        textPaint.textSize = h * 0.029f
        canvas.drawText(subMsg, w * 0.5f, top + btnH + h * 0.06f, textPaint)
    }
}
