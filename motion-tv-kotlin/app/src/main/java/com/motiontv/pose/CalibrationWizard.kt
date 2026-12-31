package com.motiontv.pose

import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

enum class CalibrationStep {
    COLOR_AND_CENTER,
    LEFT,
    RIGHT,
    JUMP,
    DUCK,
    COMPLETE
}

/**
 * 5 Adimli Kiyafet Rengi & Hareket Ogretme Sihirbazi:
 * 1) Gogusteki kiyafet rengini ortadaki kutudan 2.5 sn'de otomatik ornekle + merkez konumunu kaydet
 * 2) Sola git (3 tekrar)
 * 3) Saga git (3 tekrar)
 * 4) Zipla (3 tekrar)
 * 5) Egil (3 tekrar)
 */
class CalibrationWizard(
    private val sound: SoundEngine,
    private val onColorLocked: (y: Int, u: Int, v: Int, rgb: Int) -> Unit,
    private val onFinished: (MotionProfile) -> Unit
) {
    companion object {
        const val REQUIRED_REPS = 3
    }

    var step: CalibrationStep = CalibrationStep.COLOR_AND_CENTER
        private set

    var currentRep: Int = 0
        private set

    var waitingForReturn: Boolean = false
        private set

    var stepProgress: Float = 0f
        private set

    var liveHint: String = ""
        private set

    // Orneklenen renk degerleri
    private var sampleTimer = 0f
    private val sumYList = mutableListOf<Int>()
    private val sumUList = mutableListOf<Int>()
    private val sumVList = mutableListOf<Int>()
    private var lastSampleRgb = Color.GRAY

    var lockedY = 128
        private set
    var lockedU = 128
        private set
    var lockedV = 128
        private set
    var lockedRgb = Color.rgb(60, 230, 120)
        private set

    var calNeutralX = 0.50f
        private set
    var calBaseY = 0.50f
        private set
    private var centerLockSamplesX = mutableListOf<Float>()
    private var centerLockSamplesY = mutableListOf<Float>()

    private val leftPeaks = mutableListOf<Float>()
    private val rightPeaks = mutableListOf<Float>()
    private val jumpPeaks = mutableListOf<Float>()
    private val duckPeaks = mutableListOf<Float>()

    private var inExcursion = false
    private var excursionSec = 0f
    private var repPeakVal = 0f
    private var cooldownSec = 0f
    private var completeTimer = 0f
    private var finishedEmitted = false

    fun reset() {
        step = CalibrationStep.COLOR_AND_CENTER
        currentRep = 0
        waitingForReturn = false
        stepProgress = 0f
        liveHint = "Gogsunu ortadaki sari kutuya getir ve sabit dur"
        sampleTimer = 0f
        sumYList.clear()
        sumUList.clear()
        sumVList.clear()
        centerLockSamplesX.clear()
        centerLockSamplesY.clear()
        calNeutralX = 0.50f
        calBaseY = 0.50f
        leftPeaks.clear()
        rightPeaks.clear()
        jumpPeaks.clear()
        duckPeaks.clear()
        inExcursion = false
        excursionSec = 0f
        cooldownSec = 0.4f
        completeTimer = 0f
        finishedEmitted = false
    }

    fun isColorSamplingStep(): Boolean = step == CalibrationStep.COLOR_AND_CENTER

    fun stepTitle(): String = when (step) {
        CalibrationStep.COLOR_AND_CENTER -> "ADIM 1/5: KIYAFET RENGINI TANIT"
        CalibrationStep.LEFT -> "ADIM 2/5: SOLA GIT (3 KEZ)"
        CalibrationStep.RIGHT -> "ADIM 3/5: SAGA GIT (3 KEZ)"
        CalibrationStep.JUMP -> "ADIM 4/5: ZIPLA (3 KEZ)"
        CalibrationStep.DUCK -> "ADIM 5/5: EGIL / COMEL (3 KEZ)"
        CalibrationStep.COMPLETE -> "RENK VE PROFIL KAYDEDILDI!"
    }

    fun skipCurrentStep() {
        when (step) {
            CalibrationStep.COLOR_AND_CENTER -> finalizeColorSampling()
            CalibrationStep.LEFT -> advanceTo(CalibrationStep.RIGHT)
            CalibrationStep.RIGHT -> advanceTo(CalibrationStep.JUMP)
            CalibrationStep.JUMP -> advanceTo(CalibrationStep.DUCK)
            CalibrationStep.DUCK -> finalizeAll()
            CalibrationStep.COMPLETE -> emitFinishedIfNeeded()
        }
    }

    fun update(dt: Float, snap: ColorTrackSnapshot) {
        if (step == CalibrationStep.COMPLETE) {
            completeTimer += dt
            stepProgress = (completeTimer / 1.5f).coerceIn(0f, 1f)
            if (completeTimer >= 1.5f) {
                emitFinishedIfNeeded()
            }
            return
        }

        if (cooldownSec > 0f) {
            cooldownSec -= dt
            // Renk kilitlendikten hemen sonraki ilk 0.6 saniyede merkez X/Y'yi olc
            if (step == CalibrationStep.LEFT && snap.locked && centerLockSamplesX.size < 20) {
                centerLockSamplesX.add(snap.playerX)
                centerLockSamplesY.add(snap.playerY)
                calNeutralX = centerLockSamplesX.average().toFloat().coerceIn(0.28f, 0.72f)
                calBaseY = centerLockSamplesY.average().toFloat().coerceIn(0.22f, 0.78f)
            }
            return
        }

        when (step) {
            CalibrationStep.COLOR_AND_CENTER -> updateColorSampling(dt, snap)
            CalibrationStep.LEFT -> updateLeft(dt, snap)
            CalibrationStep.RIGHT -> updateRight(dt, snap)
            CalibrationStep.JUMP -> updateJump(dt, snap)
            CalibrationStep.DUCK -> updateDuck(dt, snap)
            CalibrationStep.COMPLETE -> {}
        }
    }

    private fun updateColorSampling(dt: Float, snap: ColorTrackSnapshot) {
        sampleTimer += dt
        sumYList.add(snap.sampleY)
        sumUList.add(snap.sampleU)
        sumVList.add(snap.sampleV)
        lastSampleRgb = snap.sampleRgb

        stepProgress = (sampleTimer / 2.6f).coerceIn(0f, 1f)
        val remain = max(1, ((2.6f - sampleTimer) + 0.99f).toInt())
        liveHint = "Gogsunu sari kutunun icine getir ($remain sn)"

        if (sampleTimer >= 2.6f) {
            finalizeColorSampling()
        }
    }

    private fun finalizeColorSampling() {
        lockedY = if (sumYList.isNotEmpty()) sumYList.average().toInt() else 128
        lockedU = if (sumUList.isNotEmpty()) sumUList.average().toInt() else 128
        lockedV = if (sumVList.isNotEmpty()) sumVList.average().toInt() else 128
        lockedRgb = lastSampleRgb
        onColorLocked(lockedY, lockedU, lockedV, lockedRgb)
        sound.playCoin()
        advanceTo(CalibrationStep.LEFT)
    }

    private fun updateLeft(dt: Float, snap: ColorTrackSnapshot) {
        if (!snap.locked) {
            liveHint = "Kiyafet rengi gorunmuyor - kameraya don"
            return
        }
        if (waitingForReturn) {
            liveHint = "Harika! Simdi ORTAYA DON"
            if (snap.playerX > calNeutralX - 0.032f) {
                waitingForReturn = false
                cooldownSec = 0.25f
            }
            return
        }

        liveHint = "Sola dogru adim at! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.playerX < calNeutralX - 0.050f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.playerX
            }
        } else {
            excursionSec += dt
            repPeakVal = min(repPeakVal, snap.playerX)
            val returning = snap.playerX > repPeakVal + 0.026f && snap.playerX > calNeutralX - 0.045f
            if (returning || excursionSec >= 0.50f) {
                leftPeaks.add(repPeakVal)
                currentRep++
                stepProgress = currentRep.toFloat() / REQUIRED_REPS
                inExcursion = false
                sound.playCoin()
                if (currentRep >= REQUIRED_REPS) {
                    advanceTo(CalibrationStep.RIGHT)
                } else {
                    waitingForReturn = true
                }
            }
        }
    }

    private fun updateRight(dt: Float, snap: ColorTrackSnapshot) {
        if (!snap.locked) {
            liveHint = "Kiyafet rengi gorunmuyor - kameraya don"
            return
        }
        if (waitingForReturn) {
            liveHint = "Harika! Simdi ORTAYA DON"
            if (snap.playerX < calNeutralX + 0.032f) {
                waitingForReturn = false
                cooldownSec = 0.25f
            }
            return
        }

        liveHint = "Saga dogru adim at! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.playerX > calNeutralX + 0.050f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.playerX
            }
        } else {
            excursionSec += dt
            repPeakVal = max(repPeakVal, snap.playerX)
            val returning = snap.playerX < repPeakVal - 0.026f && snap.playerX < calNeutralX + 0.045f
            if (returning || excursionSec >= 0.50f) {
                rightPeaks.add(repPeakVal)
                currentRep++
                stepProgress = currentRep.toFloat() / REQUIRED_REPS
                inExcursion = false
                sound.playCoin()
                if (currentRep >= REQUIRED_REPS) {
                    advanceTo(CalibrationStep.JUMP)
                } else {
                    waitingForReturn = true
                }
            }
        }
    }

    private fun updateJump(dt: Float, snap: ColorTrackSnapshot) {
        if (!snap.locked) {
            liveHint = "Kiyafet rengi gorunmuyor - kameraya don"
            return
        }
        liveHint = "Oldugun yerde ZIPLA! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.playerY < calBaseY - 0.032f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.playerY
            }
        } else {
            excursionSec += dt
            repPeakVal = min(repPeakVal, snap.playerY)
            val landed = snap.playerY > calBaseY - 0.018f && excursionSec >= 0.12f
            if (landed || excursionSec >= 0.42f) {
                jumpPeaks.add(repPeakVal)
                currentRep++
                stepProgress = currentRep.toFloat() / REQUIRED_REPS
                inExcursion = false
                cooldownSec = 0.45f
                sound.playJump()
                if (currentRep >= REQUIRED_REPS) {
                    advanceTo(CalibrationStep.DUCK)
                }
            }
        }
    }

    private fun updateDuck(dt: Float, snap: ColorTrackSnapshot) {
        if (!snap.locked) {
            liveHint = "Kiyafet rengi gorunmuyor - kameraya don"
            return
        }
        if (waitingForReturn) {
            liveHint = "Super! Simdi AYAGA KALK"
            if (snap.playerY < calBaseY + 0.030f) {
                waitingForReturn = false
                cooldownSec = 0.28f
            }
            return
        }

        liveHint = "Asagi EGIL / COMEL! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.playerY > calBaseY + 0.034f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.playerY
            }
        } else {
            excursionSec += dt
            repPeakVal = max(repPeakVal, snap.playerY)
            val stoodUp = snap.playerY < calBaseY + 0.022f && excursionSec >= 0.14f
            if (stoodUp || excursionSec >= 0.48f) {
                duckPeaks.add(repPeakVal)
                currentRep++
                stepProgress = currentRep.toFloat() / REQUIRED_REPS
                inExcursion = false
                sound.playSlide()
                if (currentRep >= REQUIRED_REPS) {
                    finalizeAll()
                } else {
                    waitingForReturn = !stoodUp
                    cooldownSec = 0.28f
                }
            }
        }
    }

    private fun advanceTo(next: CalibrationStep) {
        step = next
        currentRep = 0
        waitingForReturn = false
        inExcursion = false
        excursionSec = 0f
        stepProgress = 0f
        cooldownSec = 0.65f
    }

    private fun finalizeAll() {
        step = CalibrationStep.COMPLETE
        completeTimer = 0f
        stepProgress = 0f
        liveHint = "Kiyafet rengin ve hareketlerin hazir! Oyun basliyor..."
        sound.playStart()
    }

    private fun emitFinishedIfNeeded() {
        if (finishedEmitted) return
        finishedEmitted = true

        val avgLeft = if (leftPeaks.isNotEmpty()) leftPeaks.average().toFloat() else (calNeutralX - 0.17f)
        val avgRight = if (rightPeaks.isNotEmpty()) rightPeaks.average().toFloat() else (calNeutralX + 0.17f)
        val avgJumpY = if (jumpPeaks.isNotEmpty()) jumpPeaks.average().toFloat() else (calBaseY - 0.13f)
        val avgDuckY = if (duckPeaks.isNotEmpty()) duckPeaks.average().toFloat() else (calBaseY + 0.14f)

        val leftOff = ((calNeutralX - avgLeft) * 0.54f).coerceIn(0.040f, 0.22f)
        val rightOff = ((avgRight - calNeutralX) * 0.54f).coerceIn(0.040f, 0.22f)
        val jumpDy = ((calBaseY - avgJumpY) * 0.54f).coerceIn(0.028f, 0.18f)
        val duckDy = ((avgDuckY - calBaseY) * 0.54f).coerceIn(0.030f, 0.20f)

        val profile = MotionProfile(
            calibrated = true,
            hasColor = true,
            targetY = lockedY,
            targetU = lockedU,
            targetV = lockedV,
            targetRgb = lockedRgb,
            uvTolerance = 26,
            neutralX = calNeutralX,
            leftEnterOffset = leftOff,
            rightEnterOffset = rightOff,
            baseCenterY = calBaseY,
            jumpDeltaY = jumpDy,
            duckDeltaY = duckDy
        )
        onFinished(profile)
    }
}
