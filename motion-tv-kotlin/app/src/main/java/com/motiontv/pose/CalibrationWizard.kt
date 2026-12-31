package com.motiontv.pose

import kotlin.math.max
import kotlin.math.min

enum class CalibrationStep {
    CENTER,
    LEFT,
    RIGHT,
    JUMP,
    DUCK,
    COMPLETE
}

/**
 * 5 adimli "Hareketlerini Ogret" (3'er tekrar) kalibrasyon motoru.
 * Oyuncunun kendi odasina, mesafesine ve ziplayis/egilis tarzina gore kisisel profil cikarir.
 */
class CalibrationWizard(
    private val sound: SoundEngine,
    private val onFinished: (MotionProfile) -> Unit
) {
    companion object {
        const val REQUIRED_REPS = 3
    }

    var step: CalibrationStep = CalibrationStep.CENTER
        private set

    var currentRep: Int = 0
        private set

    var waitingForReturn: Boolean = false
        private set

    var stepProgress: Float = 0f // 0..1
        private set

    var liveHint: String = ""
        private set

    var completeTimer: Float = 0f
        private set

    // Adim 1: Merkez ornekleri
    private val centerXSamples = mutableListOf<Float>()
    private val centerTopSamples = mutableListOf<Float>()
    private val centerMeanSamples = mutableListOf<Float>()
    private var centerAccumSec = 0f

    // Referans merkez (Adim 1 sonunda kesinlesir)
    var calNeutralX: Float = 0.50f
        private set
    var calBaseTopY: Float = 0.34f
        private set
    var calBaseMeanY: Float = 0.52f
        private set

    // Adim 2-5: 3'er tekrar tepe degerleri
    private val leftPeaks = mutableListOf<Float>()
    private val rightPeaks = mutableListOf<Float>()
    private val jumpTopPeaks = mutableListOf<Float>()
    private val duckTopPeaks = mutableListOf<Float>()
    private val duckMeanPeaks = mutableListOf<Float>()

    // Tekrar takip gecici degiskenleri
    private var inExcursion = false
    private var excursionSec = 0f
    private var repPeakVal = 0f
    private var repPeakMeanVal = 0f
    private var cooldownSec = 0f
    private var finishedEmitted = false

    fun reset() {
        step = CalibrationStep.CENTER
        currentRep = 0
        waitingForReturn = false
        stepProgress = 0f
        liveHint = "Ortada dur ve yerinde hafifce kos / sallan"
        completeTimer = 0f
        centerXSamples.clear()
        centerTopSamples.clear()
        centerMeanSamples.clear()
        centerAccumSec = 0f
        calNeutralX = 0.50f
        calBaseTopY = 0.34f
        calBaseMeanY = 0.52f
        leftPeaks.clear()
        rightPeaks.clear()
        jumpTopPeaks.clear()
        duckTopPeaks.clear()
        duckMeanPeaks.clear()
        inExcursion = false
        excursionSec = 0f
        cooldownSec = 0.4f
        finishedEmitted = false
    }

    fun stepNumber(): Int = when (step) {
        CalibrationStep.CENTER -> 1
        CalibrationStep.LEFT -> 2
        CalibrationStep.RIGHT -> 3
        CalibrationStep.JUMP -> 4
        CalibrationStep.DUCK -> 5
        CalibrationStep.COMPLETE -> 5
    }

    fun stepTitle(): String = when (step) {
        CalibrationStep.CENTER -> "ADIM 1/5: MERKEZ DURUSU"
        CalibrationStep.LEFT -> "ADIM 2/5: SOLA GIT (3 KEZ)"
        CalibrationStep.RIGHT -> "ADIM 3/5: SAGA GIT (3 KEZ)"
        CalibrationStep.JUMP -> "ADIM 4/5: ZIPLA (3 KEZ)"
        CalibrationStep.DUCK -> "ADIM 5/5: EGIL / COMEL (3 KEZ)"
        CalibrationStep.COMPLETE -> "KALIBRASYON TAMAMLANDI!"
    }

    fun skipCurrentStep() {
        when (step) {
            CalibrationStep.CENTER -> finalizeCenter()
            CalibrationStep.LEFT -> advanceTo(CalibrationStep.RIGHT)
            CalibrationStep.RIGHT -> advanceTo(CalibrationStep.JUMP)
            CalibrationStep.JUMP -> advanceTo(CalibrationStep.DUCK)
            CalibrationStep.DUCK -> finalizeAll()
            CalibrationStep.COMPLETE -> emitFinishedIfNeeded()
        }
    }

    fun update(dt: Float, snap: MotionSnapshot) {
        if (step == CalibrationStep.COMPLETE) {
            completeTimer += dt
            stepProgress = (completeTimer / 1.6f).coerceIn(0f, 1f)
            if (completeTimer >= 1.6f) {
                emitFinishedIfNeeded()
            }
            return
        }

        if (cooldownSec > 0f) {
            cooldownSec -= dt
            return
        }

        when (step) {
            CalibrationStep.CENTER -> updateCenter(dt, snap)
            CalibrationStep.LEFT -> updateLeft(dt, snap)
            CalibrationStep.RIGHT -> updateRight(dt, snap)
            CalibrationStep.JUMP -> updateJump(dt, snap)
            CalibrationStep.DUCK -> updateDuck(dt, snap)
            CalibrationStep.COMPLETE -> {}
        }
    }

    private fun updateCenter(dt: Float, snap: MotionSnapshot) {
        liveHint = "Ortada dur ve hafifce hareket et (${((1f - stepProgress) * 2.5f).toInt() + 1} sn)"
        if (snap.hasMotionNow && snap.motionCount >= 22) {
            centerXSamples.add(snap.playerX)
            centerTopSamples.add(snap.topY)
            centerMeanSamples.add(snap.meanY)
            centerAccumSec += dt
            stepProgress = (centerAccumSec / 2.4f).coerceIn(0f, 1f)
            if (centerAccumSec >= 2.4f && centerXSamples.size >= 12) {
                finalizeCenter()
            }
        }
    }

    private fun finalizeCenter() {
        calNeutralX = trimmedMean(centerXSamples, 0.50f).coerceIn(0.28f, 0.72f)
        calBaseTopY = trimmedMean(centerTopSamples, 0.34f).coerceIn(0.14f, 0.65f)
        calBaseMeanY = trimmedMean(centerMeanSamples, 0.52f).coerceIn(0.25f, 0.80f)
        sound.playCoin()
        advanceTo(CalibrationStep.LEFT)
    }

    private fun updateLeft(dt: Float, snap: MotionSnapshot) {
        if (waitingForReturn) {
            liveHint = "Guzel! Simdi ORTAYA DON"
            if (snap.playerX > calNeutralX - 0.032f) {
                waitingForReturn = false
                cooldownSec = 0.28f
            }
            return
        }

        liveHint = "Sola dogru adim at! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.hasMotionNow && snap.playerX < calNeutralX - 0.050f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.playerX
            }
        } else {
            excursionSec += dt
            if (snap.hasMotionNow) {
                repPeakVal = min(repPeakVal, snap.playerX)
            }
            // Merkeze donmeye basladiysa veya solda 0.55 sn kaldiysa tekrari kaydet
            val returning = snap.playerX > repPeakVal + 0.028f && snap.playerX > calNeutralX - 0.045f
            if (returning || excursionSec >= 0.55f) {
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

    private fun updateRight(dt: Float, snap: MotionSnapshot) {
        if (waitingForReturn) {
            liveHint = "Guzel! Simdi ORTAYA DON"
            if (snap.playerX < calNeutralX + 0.032f) {
                waitingForReturn = false
                cooldownSec = 0.28f
            }
            return
        }

        liveHint = "Saga dogru adim at! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.hasMotionNow && snap.playerX > calNeutralX + 0.050f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.playerX
            }
        } else {
            excursionSec += dt
            if (snap.hasMotionNow) {
                repPeakVal = max(repPeakVal, snap.playerX)
            }
            val returning = snap.playerX < repPeakVal - 0.028f && snap.playerX < calNeutralX + 0.045f
            if (returning || excursionSec >= 0.55f) {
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

    private fun updateJump(dt: Float, snap: MotionSnapshot) {
        liveHint = "Oldugun yerde ZIPLA! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.hasMotionNow && snap.motionCount >= 28 && snap.topY < calBaseTopY - 0.032f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.topY
            }
        } else {
            excursionSec += dt
            if (snap.hasMotionNow) {
                repPeakVal = min(repPeakVal, snap.topY)
            }
            val landed = snap.topY > calBaseTopY - 0.018f && excursionSec >= 0.14f
            if (landed || excursionSec >= 0.45f) {
                jumpTopPeaks.add(repPeakVal)
                currentRep++
                stepProgress = currentRep.toFloat() / REQUIRED_REPS
                inExcursion = false
                cooldownSec = 0.55f
                sound.playJump()
                if (currentRep >= REQUIRED_REPS) {
                    advanceTo(CalibrationStep.DUCK)
                }
            }
        }
    }

    private fun updateDuck(dt: Float, snap: MotionSnapshot) {
        if (waitingForReturn) {
            liveHint = "Harika! Simdi AYAGA KALK"
            if (snap.hasMotionNow && snap.topY < calBaseTopY + 0.032f) {
                waitingForReturn = false
                cooldownSec = 0.35f
            } else {
                excursionSec += dt
                if (excursionSec >= 1.1f) {
                    waitingForReturn = false
                }
            }
            return
        }

        liveHint = "Asagi EGIL / COMEL! (${currentRep + 1} / $REQUIRED_REPS)"
        if (!inExcursion) {
            if (snap.hasMotionNow && snap.motionCount >= 25 && snap.topY > calBaseTopY + 0.034f) {
                inExcursion = true
                excursionSec = 0f
                repPeakVal = snap.topY
                repPeakMeanVal = snap.meanY
            }
        } else {
            excursionSec += dt
            if (snap.hasMotionNow) {
                repPeakVal = max(repPeakVal, snap.topY)
                repPeakMeanVal = max(repPeakMeanVal, snap.meanY)
            }
            val stoodUp = snap.topY < calBaseTopY + 0.022f && excursionSec >= 0.16f
            if (stoodUp || excursionSec >= 0.50f) {
                duckTopPeaks.add(repPeakVal)
                duckMeanPeaks.add(repPeakMeanVal)
                currentRep++
                stepProgress = currentRep.toFloat() / REQUIRED_REPS
                inExcursion = false
                excursionSec = 0f
                sound.playSlide()
                if (currentRep >= REQUIRED_REPS) {
                    finalizeAll()
                } else {
                    waitingForReturn = !stoodUp
                    cooldownSec = 0.30f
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
        liveHint = "Kisisel hareket profilin kaydedildi! Oyun basliyor..."
        sound.playStart()
    }

    private fun emitFinishedIfNeeded() {
        if (finishedEmitted) return
        finishedEmitted = true

        val avgLeft = if (leftPeaks.isNotEmpty()) leftPeaks.average().toFloat() else (calNeutralX - 0.18f)
        val avgRight = if (rightPeaks.isNotEmpty()) rightPeaks.average().toFloat() else (calNeutralX + 0.18f)
        val avgJumpTop = if (jumpTopPeaks.isNotEmpty()) jumpTopPeaks.average().toFloat() else (calBaseTopY - 0.13f)
        val avgDuckTop = if (duckTopPeaks.isNotEmpty()) duckTopPeaks.average().toFloat() else (calBaseTopY + 0.15f)
        val avgDuckMean = if (duckMeanPeaks.isNotEmpty()) duckMeanPeaks.average().toFloat() else (calBaseMeanY + 0.09f)

        // Esikleri oyuncunun gosterdigi mesafenin yaklasik %54'une kur (ne zor ne de yanlis tetiklemeli)
        val leftOff = ((calNeutralX - avgLeft) * 0.54f).coerceIn(0.042f, 0.22f)
        val rightOff = ((avgRight - calNeutralX) * 0.54f).coerceIn(0.042f, 0.22f)
        val jumpDy = ((calBaseTopY - avgJumpTop) * 0.54f).coerceIn(0.028f, 0.16f)
        val duckDy = ((avgDuckTop - calBaseTopY) * 0.54f).coerceIn(0.030f, 0.18f)
        val duckMeanDy = ((avgDuckMean - calBaseMeanY) * 0.42f).coerceIn(0.012f, 0.12f)

        val profile = MotionProfile(
            calibrated = true,
            neutralX = calNeutralX,
            leftEnterOffset = leftOff,
            rightEnterOffset = rightOff,
            baseTopY = calBaseTopY,
            baseMeanY = calBaseMeanY,
            jumpDeltaY = jumpDy,
            duckDeltaY = duckDy,
            duckMeanDeltaY = duckMeanDy
        )
        onFinished(profile)
    }

    private fun trimmedMean(values: List<Float>, fallback: Float): Float {
        if (values.isEmpty()) return fallback
        val sorted = values.sorted()
        val cut = sorted.size / 5
        val slice = if (sorted.size >= 6) sorted.subList(cut, sorted.size - cut) else sorted
        var sum = 0f
        for (v in slice) sum += v
        return sum / slice.size
    }
}
