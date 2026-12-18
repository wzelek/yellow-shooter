package com.yellowshooter.app

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Binds CameraX preview + low-res analysis and runs the vest detector on
 * the reticle-sized crop only. Screen<->sensor mapping keeps the crop
 * aligned with the on-screen reticle in any device/display orientation.
 */
class CameraController(
    private val context: Context,
    private val detector: VestDetector,
    private val reticleRadiusScreen: () -> Float,
    private val reticleCenterScreen: () -> PointF,
    private val screenSize: () -> Pair<Int, Int>,
    private val wideScanEnabled: () -> Boolean,
    private val allyColorProvider: () -> VestColor?,
) {
    companion object {
        private const val TAG = "CameraController"
        private const val ANALYSIS_W = 640
        private const val ANALYSIS_H = 480
        private const val WIDE_SCAN_EVERY = 5      // wide ally scan runs at ~1/5 of frame rate
        private const val MAX_WIDE_BLOBS = 6
        private const val WIDE_MIN_BLOB_FRAC = 3   // per 1000 of sampled pixels (noise floor)
        private const val CONTACT_EXPIRE_MS = 2500L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val analyzerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ys-vest-analyzer")
    }
    private var displayRotCache = 0
    private var displayRotCacheTs = 0L
    private var sensorRotCache = -1

    // ally radar state (analyzer thread only)
    private var frameCounter = 0
    private var nextContactId = 1
    private val contacts = ArrayList<VestDetector.AllyContact>()

    /**
     * Rotation that must be applied to the sensor frame to view it upright
     * on the device's natural orientation. CameraX does not expose this on
     * the analyzer image, so we read LENS_POSE_ROTATION (API 28+, a
     * rotation vector: axis * angle in radians) and snap its magnitude to
     * the nearest 90 degrees. Fallback: 90 — the overwhelming majority of
     * phone back cameras. A wrong value only misplaces the lock box and the
     * crop size slightly; the centered crop itself is rotation-invariant.
     */
    private fun sensorRotationDeg(): Int {
        if (sensorRotCache >= 0) return sensorRotCache
        var deg = 90
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            try {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                val backId = cm.cameraIdList.firstOrNull { id ->
                    cm.getCameraCharacteristics(id)
                        .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                        android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
                }
                val v = backId?.let {
                    cm.getCameraCharacteristics(it)
                        .get(android.hardware.camera2.CameraCharacteristics.LENS_POSE_ROTATION)
                }
                if (v != null && v.size == 3) {
                    val angleRad = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                    val angleDeg = Math.toDegrees(angleRad.toDouble())
                    val snapped = ((angleDeg / 90.0).roundToInt() * 90) % 360
                    if (snapped in 0..270) deg = snapped
                }
            } catch (_: Exception) {
                // keep the 90-degree fallback
            }
        }
        sensorRotCache = deg
        return sensorRotCache
    }

    fun start(owner: LifecycleOwner, previewView: PreviewView, onError: (String) -> Unit) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(ANALYSIS_W, ANALYSIS_H))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analyzerExecutor, FrameAnalyzer())
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (t: Throwable) {
                Log.e(TAG, "camera bind failed", t)
                mainHandler.post { onError("Kamera nie mogła się uruchomić: ${t.message}") }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        analyzerExecutor.shutdown()
    }

    private inner class FrameAnalyzer : ImageAnalysis.Analyzer {
        override fun analyze(image: ImageProxy) {
            try {
                if (image.format != ImageFormat.YUV_420_888) return
                process(image)
            } catch (t: Throwable) {
                Log.w(TAG, "analyze failed", t)
            } finally {
                try {
                    image.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun process(image: ImageProxy) {
        val iw = image.width
        val ih = image.height
        if (iw < 64 || ih < 64) return

        val (sw, sh) = screenSize()
        if (sw <= 0 || sh <= 0) return

        val rEff = ((sensorRotationDeg() - displayRotationDeg()) % 360 + 360) % 360
        val swapped = rEff % 180 == 90
        val dispW = if (swapped) ih else iw
        val dispH = if (swapped) iw else ih
        val scale = maxOf(sw.toFloat() / dispW, sh.toFloat() / dispH)

        // Reticle circle (screen px) -> sensor-px radius (rotation-invariant).
        val cropRadius = reticleRadiusScreen() * 1.25f / scale
        var cw = (cropRadius * 2).toInt()
        var ch = cw
        cw = cw.coerceIn(48, iw - iw % 2)
        ch = ch.coerceIn(48, ih - ih % 2)
        cw -= cw % 2
        ch -= ch % 2
        if (cw < 48 || ch < 48) return

        // Reticle center: screen -> display frame -> sensor coords.
        val cScreen = reticleCenterScreen()
        val fx = dispW / 2f + (cScreen.x - sw / 2f) / scale
        val fy = dispH / 2f + (cScreen.y - sh / 2f) / scale
        val scx: Float
        val scy: Float
        when (rEff) {
            0 -> { scx = fx; scy = fy }
            90 -> { scx = fy; scy = ih - fx }
            180 -> { scx = iw - fx; scy = ih - fy }
            else -> { scx = iw - fy; scy = fx }
        }
        var cx = (scx - cw / 2f).toInt()
        var cy = (scy - ch / 2f).toInt()
        cx = cx.coerceIn(0, iw - cw)
        cy = cy.coerceIn(0, ih - ch)

        val raw = detector.packAndDetect(image, cx, cy, cw, ch)
        val ts = SystemClock.elapsedRealtime()
        detector.lastFrameTs = ts
        if (raw != null && raw.hitFlag != 0) {
            val color = VestColor.fromFlag(raw.hitFlag)
            if (color != null) {
                // centroid: sensor -> display frame -> screen
                val sxSensor = cx + raw.cxN * cw
                val sySensor = cy + raw.cyN * ch
                val cfx: Float
                val cfy: Float
                when (rEff) {
                    0 -> { cfx = sxSensor; cfy = sySensor }
                    90 -> { cfx = ih - sySensor; cfy = sxSensor }
                    180 -> { cfx = iw - sxSensor; cfy = ih - sySensor }
                    else -> { cfx = sySensor; cfy = iw - sxSensor }
                }
                val px = sw / 2f + (cfx - dispW / 2f) * scale
                val py = sh / 2f + (cfy - dispH / 2f) * scale
                detector.submit(VestDetector.Hit(ts, color, raw.blobPx, raw.areaFrac, px, py))
            }
        }

        // wide ally scan at a lower rate (full frame, coarse grid)
        if (wideScanEnabled() && frameCounter++ % WIDE_SCAN_EVERY == 0) {
            wideScan(image, ts)
        }
    }

    /**
     * Scans the full frame for ally vests (team mode), tracks contacts in the
     * camera frame (bearing + rough distance from blob area) and publishes an
     * immutable snapshot for the HUD radar.
     */
    private fun wideScan(image: ImageProxy, ts: Long) {
        val ally = allyColorProvider() ?: return
        val iw = image.width
        val ih = image.height
        if (iw < 64 || ih < 64 || iw % 2 != 0 || ih % 2 != 0) return
        val blobs = detector.detectBlobs(image, 0, 0, iw, ih, MAX_WIDE_BLOBS, WIDE_MIN_BLOB_FRAC)

        contacts.removeAll { ts - it.lastSeenTs > CONTACT_EXPIRE_MS }
        val step = maxOf(1, maxOf(iw, ih) / 80) // must mirror the native grid step
        for (b in blobs) {
            if (b.color != ally) continue
            val bearing = RadarMath.bearingFromNormX(b.cxN)
            val dist = RadarMath.distanceMeters(b.areaPx, step, iw)
            if (dist == Float.MAX_VALUE || dist > RadarMath.MAX_RANGE_M) continue

            var best: VestDetector.AllyContact? = null
            var bestScore = Float.MAX_VALUE
            for (c in contacts) {
                val db = abs(RadarMath.angleDiff(c.bearingRad, bearing))
                val dd = abs(c.distanceM - dist)
                if (db < 0.5f && dd < 2.5f) {
                    val s = db + dd / 4f
                    if (s < bestScore) {
                        bestScore = s
                        best = c
                    }
                }
            }
            if (best != null) {
                best.bearingRad += RadarMath.angleDiff(bearing, best.bearingRad) * 0.4f
                best.distanceM += (dist - best.distanceM) * 0.4f
                best.lastSeenTs = ts
            } else {
                contacts.add(VestDetector.AllyContact(nextContactId++, bearing, dist, ts))
            }
        }
        detector.allySnapshot = contacts.map {
            VestDetector.AllyContact(it.id, it.bearingRad, it.distanceM, it.lastSeenTs)
        }
    }

    private fun displayRotationDeg(): Int {
        val now = SystemClock.elapsedRealtime()
        if (now - displayRotCacheTs > 1000) {
            displayRotCacheTs = now
            displayRotCache = try {
                @Suppress("DEPRECATION")
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                @Suppress("DEPRECATION")
                when (wm.defaultDisplay.rotation) {
                    Surface.ROTATION_90 -> 90
                    Surface.ROTATION_270 -> 270
                    else -> 0
                }
            } catch (_: Exception) {
                0
            }
        }
        return displayRotCache
    }
}