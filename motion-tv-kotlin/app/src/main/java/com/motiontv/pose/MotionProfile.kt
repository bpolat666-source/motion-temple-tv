package com.motiontv.pose

import android.content.SharedPreferences

/**
 * Oyuncunun kendi hareketlerini ogreterek olusturdugu kisisel referans profili.
 * TV hafizasinda (SharedPreferences) saklanir.
 */
data class MotionProfile(
    val calibrated: Boolean = false,
    val neutralX: Float = 0.50f,
    val leftEnterOffset: Float = 0.095f,
    val rightEnterOffset: Float = 0.095f,
    val baseTopY: Float = 0.34f,
    val baseMeanY: Float = 0.52f,
    val jumpDeltaY: Float = 0.072f,
    val duckDeltaY: Float = 0.082f,
    val duckMeanDeltaY: Float = 0.038f
) {
    fun saveTo(prefs: SharedPreferences) {
        prefs.edit()
            .putBoolean("prof_calibrated", calibrated)
            .putFloat("prof_neutral_x", neutralX)
            .putFloat("prof_left_off", leftEnterOffset)
            .putFloat("prof_right_off", rightEnterOffset)
            .putFloat("prof_base_top_y", baseTopY)
            .putFloat("prof_base_mean_y", baseMeanY)
            .putFloat("prof_jump_dy", jumpDeltaY)
            .putFloat("prof_duck_dy", duckDeltaY)
            .putFloat("prof_duck_mean_dy", duckMeanDeltaY)
            .apply()
    }

    companion object {
        fun loadFrom(prefs: SharedPreferences): MotionProfile {
            return MotionProfile(
                calibrated = prefs.getBoolean("prof_calibrated", false),
                neutralX = prefs.getFloat("prof_neutral_x", 0.50f).coerceIn(0.25f, 0.75f),
                leftEnterOffset = prefs.getFloat("prof_left_off", 0.095f).coerceIn(0.035f, 0.25f),
                rightEnterOffset = prefs.getFloat("prof_right_off", 0.095f).coerceIn(0.035f, 0.25f),
                baseTopY = prefs.getFloat("prof_base_top_y", 0.34f).coerceIn(0.10f, 0.75f),
                baseMeanY = prefs.getFloat("prof_base_mean_y", 0.52f).coerceIn(0.20f, 0.85f),
                jumpDeltaY = prefs.getFloat("prof_jump_dy", 0.072f).coerceIn(0.025f, 0.20f),
                duckDeltaY = prefs.getFloat("prof_duck_dy", 0.082f).coerceIn(0.028f, 0.24f),
                duckMeanDeltaY = prefs.getFloat("prof_duck_mean_dy", 0.038f).coerceIn(0.010f, 0.16f)
            )
        }
    }
}
