package com.motiontv.pose

import android.content.SharedPreferences
import android.graphics.Color

/**
 * Oyuncunun kiyafet rengi (YUV) ve kisisel hareket esiklerini saklar.
 */
data class MotionProfile(
    val calibrated: Boolean = false,
    val hasColor: Boolean = false,
    val targetY: Int = 128,
    val targetU: Int = 128,
    val targetV: Int = 128,
    val targetRgb: Int = Color.rgb(60, 230, 120),
    val uvTolerance: Int = 26,
    val neutralX: Float = 0.50f,
    val leftEnterOffset: Float = 0.095f,
    val rightEnterOffset: Float = 0.095f,
    val baseCenterY: Float = 0.50f,
    val jumpDeltaY: Float = 0.075f,
    val duckDeltaY: Float = 0.085f
) {
    fun saveTo(prefs: SharedPreferences) {
        prefs.edit()
            .putBoolean("v6_calibrated", calibrated)
            .putBoolean("v6_has_color", hasColor)
            .putInt("v6_target_y", targetY)
            .putInt("v6_target_u", targetU)
            .putInt("v6_target_v", targetV)
            .putInt("v6_target_rgb", targetRgb)
            .putInt("v6_uv_tol", uvTolerance)
            .putFloat("v6_neutral_x", neutralX)
            .putFloat("v6_left_off", leftEnterOffset)
            .putFloat("v6_right_off", rightEnterOffset)
            .putFloat("v6_base_cy", baseCenterY)
            .putFloat("v6_jump_dy", jumpDeltaY)
            .putFloat("v6_duck_dy", duckDeltaY)
            .apply()
    }

    companion object {
        fun loadFrom(prefs: SharedPreferences): MotionProfile {
            return MotionProfile(
                calibrated = prefs.getBoolean("v6_calibrated", false),
                hasColor = prefs.getBoolean("v6_has_color", false),
                targetY = prefs.getInt("v6_target_y", 128).coerceIn(10, 245),
                targetU = prefs.getInt("v6_target_u", 128).coerceIn(0, 255),
                targetV = prefs.getInt("v6_target_v", 128).coerceIn(0, 255),
                targetRgb = prefs.getInt("v6_target_rgb", Color.rgb(60, 230, 120)),
                uvTolerance = prefs.getInt("v6_uv_tol", 26).coerceIn(14, 48),
                neutralX = prefs.getFloat("v6_neutral_x", 0.50f).coerceIn(0.25f, 0.75f),
                leftEnterOffset = prefs.getFloat("v6_left_off", 0.095f).coerceIn(0.035f, 0.25f),
                rightEnterOffset = prefs.getFloat("v6_right_off", 0.095f).coerceIn(0.035f, 0.25f),
                baseCenterY = prefs.getFloat("v6_base_cy", 0.50f).coerceIn(0.18f, 0.82f),
                jumpDeltaY = prefs.getFloat("v6_jump_dy", 0.075f).coerceIn(0.025f, 0.20f),
                duckDeltaY = prefs.getFloat("v6_duck_dy", 0.085f).coerceIn(0.028f, 0.24f)
            )
        }
    }
}
