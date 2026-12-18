package com.yellowshooter.app

import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pure math for the ally radar: bearing from the camera frame and distance
 * estimation from blob area. No Android dependencies — unit-testable.
 */
object RadarMath {
    /** Assumed horizontal FOV of the phone main camera (~60 degrees). */
    const val DEFAULT_H_FOV_RAD = 1.0472f
    /** Physical vest width (m) — distance estimation baseline. */
    const val VEST_WIDTH_M = 0.5f
    /** Vest aspect ratio width/height (~0.62). */
    const val VEST_ASPECT = 0.62f
    /** Radar display/valid range cap (m). */
    const val MAX_RANGE_M = 12f

    fun focalPx(imgW: Int, hFovRad: Float = DEFAULT_H_FOV_RAD): Float =
        (imgW / 2f) / tan(hFovRad / 2f)

    /** Normalized x [0..1] within the frame -> bearing off the optical axis (rad, + = right). */
    fun bearingFromNormX(xN: Float, hFovRad: Float = DEFAULT_H_FOV_RAD): Float =
        atan((xN - 0.5f) * 2f * tan(hFovRad / 2f))

    /**
     * Distance estimate (m) from a blob's area on the detector's downsampled
     * grid. The detector samples every [step] px; [areaPx] is the blob area
     * in sampled pixels. Rough by design (pinhole model, fixed vest size).
     */
    fun distanceMeters(
        areaPx: Int,
        step: Int,
        imgW: Int,
        hFovRad: Float = DEFAULT_H_FOV_RAD,
        vestWidthM: Float = VEST_WIDTH_M,
    ): Float {
        if (areaPx <= 0 || step <= 0 || imgW <= 0) return Float.MAX_VALUE
        val widthFull = step * sqrt(VEST_ASPECT * areaPx)
        if (widthFull < 1f) return Float.MAX_VALUE
        return vestWidthM * focalPx(imgW, hFovRad) / widthFull
    }

    /** Smallest signed angle between two bearings (rad), wrapped to [-pi, pi]. */
    fun angleDiff(a: Float, b: Float): Float = atan2(sin(a - b), cos(a - b))
}