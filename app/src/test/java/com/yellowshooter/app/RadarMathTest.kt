package com.yellowshooter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RadarMathTest {

    @Test
    fun bearingCenterIsZero() {
        assertEquals(0f, RadarMath.bearingFromNormX(0.5f), 1e-4f)
    }

    @Test
    fun bearingEdgesApproxHalfFov() {
        val half = RadarMath.DEFAULT_H_FOV_RAD / 2f // ~30 degrees
        assertEquals(half, RadarMath.bearingFromNormX(1f), 0.01f)
        assertEquals(-half, RadarMath.bearingFromNormX(0f), 0.01f)
    }

    @Test
    fun focalPxSanity() {
        // 640 px wide, 60 deg FOV -> focal ~ 554 px
        assertEquals(554f, RadarMath.focalPx(640), 5f)
    }

    @Test
    fun distanceEstimateRoundTrip() {
        // synthetic vest: 0.5 m wide at 4 m in a 640 px frame, detector step 8
        val focal = RadarMath.focalPx(640)
        val widthFull = 0.5f / 4f * focal
        val heightFull = widthFull / RadarMath.VEST_ASPECT
        val areaFull = widthFull * heightFull
        val areaGrid = (areaFull / 64).toInt() // step^2
        val d = RadarMath.distanceMeters(areaGrid, 8, 640)
        assertEquals(4f, d, 0.6f)
    }

    @Test
    fun distanceCloserIsSmaller() {
        val far = RadarMath.distanceMeters(50, 8, 640)
        val near = RadarMath.distanceMeters(200, 8, 640)
        assertTrue(near < far)
    }

    @Test
    fun distanceDegenerate() {
        assertEquals(Float.MAX_VALUE, RadarMath.distanceMeters(0, 8, 640), 0f)
        assertEquals(Float.MAX_VALUE, RadarMath.distanceMeters(-5, 8, 640), 0f)
        assertEquals(Float.MAX_VALUE, RadarMath.distanceMeters(10, 0, 640), 0f)
    }

    @Test
    fun angleDiffWraps() {
        // 3.0 rad vs -3.0 rad are ~0.28 rad apart through the +/-pi wrap
        assertTrue(abs(RadarMath.angleDiff(3.0f, -3.0f)) < 0.4f)
        assertEquals(0f, RadarMath.angleDiff(1f, 1f), 1e-5f)
        assertEquals(0.5f, RadarMath.angleDiff(1.5f, 1.0f), 1e-5f)
    }
}