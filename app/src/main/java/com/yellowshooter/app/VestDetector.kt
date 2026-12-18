package com.yellowshooter.app

import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

enum class VestColor {
    YELLOW, RED;

    companion object {
        fun fromFlag(flag: Int): VestColor? = when (flag) {
            1 -> YELLOW
            2 -> RED
            else -> null
        }
    }
}

/**
 * Wraps the native (C++) vest detector and keeps a short ring buffer of
 * recent camera hits so a fire event can be checked against the frames
 * captured around the trigger pull.
 *
 * The native library only ever sees the small reticle crop — never the
 * full camera frame.
 */
class VestDetector {
    companion object {
        init {
            System.loadLibrary("vestdetect")
        }

        private external fun nativeDetect(
            y: ByteArray, yRowStride: Int,
            u: ByteArray, uRowStride: Int, uPixelStride: Int,
            v: ByteArray, vRowStride: Int, vPixelStride: Int,
            cropW: Int, cropH: Int,
            out: IntArray,
        ): Int

        private external fun nativeDetectBlobs(
            y: ByteArray, yRowStride: Int,
            u: ByteArray, uRowStride: Int, uPixelStride: Int,
            v: ByteArray, vRowStride: Int, vPixelStride: Int,
            cropW: Int, cropH: Int,
            maxBlobs: Int, minBlobFracX1000: Int,
            out: FloatArray,
        ): Int
    }

    data class RawDetect(
        val hitFlag: Int,
        val blobPx: Int,
        val cxN: Float,
        val cyN: Float,
        val areaFrac: Float,
        val yellowTotal: Int,
        val redTotal: Int,
    )

    data class Hit(
        val tsMs: Long,
        val color: VestColor,
        val blobPx: Int,
        val areaFrac: Float,
        val cxScreen: Float,
        val cyScreen: Float,
    )

    /** One detected vest blob from a wide scan (ally radar). */
    data class BlobHit(val color: VestColor, val areaPx: Int, val cxN: Float, val cyN: Float)

    /** A tracked ally contact in the camera frame (bearing + estimated distance). */
    data class AllyContact(val id: Int, var bearingRad: Float, var distanceM: Float, var lastSeenTs: Long)

    /** Immutable snapshot of tracked ally contacts, refreshed by the analyzer. */
    @Volatile
    var allySnapshot: List<AllyContact> = emptyList()

    private val outBuf = IntArray(7)
    private val lock = Any()
    private val recent = ArrayDeque<Hit>()
    private val recentWindowMs = 700L

    @Volatile
    var latest: Hit? = null
        private set

    @Volatile
    var lastFrameTs: Long = 0L

    private var yPacked = ByteArray(0)
    private var uPacked = ByteArray(0)
    private var vPacked = ByteArray(0)

    /**
     * Copies the reticle crop out of [image] (YUV_420_888, any plane layout:
     * planar or NV12/NV21-interleaved) into tight-packed buffers and runs
     * the native detector on it. Returns null if the layout is unsupported.
     */
    fun packAndDetect(image: ImageProxy, cropX: Int, cropY: Int, cropW: Int, cropH: Int): RawDetect? {
        if (!packPlanes(image, cropX, cropY, cropW, cropH)) return null
        nativeDetect(
            yPacked, cropW,
            uPacked, packedUSpan, packedUPs,
            vPacked, packedVSpan, packedVPs,
            cropW, cropH, outBuf,
        )
        return RawDetect(
            outBuf[0], outBuf[1],
            outBuf[2] / 1000f, outBuf[3] / 1000f, outBuf[4] / 10000f,
            outBuf[5], outBuf[6],
        )
    }

    /** Wide multi-blob scan (ally radar) over [cropW]x[cropH] starting at the crop origin. */
    fun detectBlobs(
        image: ImageProxy, cropX: Int, cropY: Int, cropW: Int, cropH: Int,
        maxBlobs: Int, minBlobFracX1000: Int,
    ): List<BlobHit> {
        if (!packPlanes(image, cropX, cropY, cropW, cropH)) return emptyList()
        val out = FloatArray(1 + 4 * maxBlobs)
        val n = nativeDetectBlobs(
            yPacked, cropW,
            uPacked, packedUSpan, packedUPs,
            vPacked, packedVSpan, packedVPs,
            cropW, cropH, maxBlobs, minBlobFracX1000, out,
        )
        if (n <= 0) return emptyList()
        val list = ArrayList<BlobHit>(n)
        for (i in 0 until n) {
            val b = 1 + i * 4
            val color = VestColor.fromFlag(out[b].toInt()) ?: continue
            list.add(BlobHit(color, out[b + 1].toInt(), out[b + 2], out[b + 3]))
        }
        return list
    }

    private var packedUSpan = 0
    private var packedVSpan = 0
    private var packedUPs = 1
    private var packedVPs = 1

    private fun packPlanes(image: ImageProxy, cropX: Int, cropY: Int, cropW: Int, cropH: Int): Boolean {
        val planes = image.planes
        val yp = planes[0]
        val up = planes[1]
        val vp = planes[2]
        if (yp.pixelStride != 1) return false
        if (up.pixelStride !in 1..2 || vp.pixelStride !in 1..2) return false

        val chromaRows = (cropH + 1) / 2
        val chromaCols = (cropW + 1) / 2
        val uSpan = chromaCols * up.pixelStride
        val vSpan = chromaCols * vp.pixelStride
        packedUSpan = uSpan
        packedVSpan = vSpan
        packedUPs = up.pixelStride
        packedVPs = vp.pixelStride

        ensureCapacity(cropW * cropH, uSpan * chromaRows, vSpan * chromaRows)

        // CameraX does not expose Plane.bufferOffset, so we branch on layout:
        if (!copyRows(yp.buffer, yp.rowStride, cropX, cropW, cropH, yPacked, cropW)) return false
        if (up.pixelStride == 2 && vp.pixelStride == 2) {
            // NV21-style: one shared UV buffer, V at even bytes, U at odd.
            // This is the dominant Android camera layout; NV12 devices would
            // need the two byte offsets swapped.
            val buf = up.buffer
            if (!copyRows(buf, up.rowStride, (cropX / 2) * 2, uSpan, chromaRows, uPacked, uSpan)) return false
            if (!copyRows(buf, up.rowStride, (cropX / 2) * 2 + 1, vSpan, chromaRows, vPacked, vSpan)) return false
        } else {
            if (!copyRows(up.buffer, up.rowStride, cropX / 2, uSpan, chromaRows, uPacked, uSpan)) return false
            if (!copyRows(vp.buffer, vp.rowStride, cropX / 2, vSpan, chromaRows, vPacked, vSpan)) return false
        }
        return true
    }

    private fun ensureCapacity(ySize: Int, uSize: Int, vSize: Int) {
        if (yPacked.size < ySize) yPacked = ByteArray(ySize)
        if (uPacked.size < uSize) uPacked = ByteArray(uSize)
        if (vPacked.size < vSize) vPacked = ByteArray(vSize)
    }

    /**
     * Copies [rowCount] rows of [rowBytes] bytes starting at byte [rowStart]
     * of each row into [dst] with tight [dstStride]. Returns false if the
     * source buffer is too small for the requested layout.
     */
    private fun copyRows(
        src: ByteBuffer, rowStride: Int,
        rowStart: Int, rowBytes: Int, rowCount: Int,
        dst: ByteArray, dstStride: Int,
    ): Boolean {
        val b = src.duplicate()
        val cap = b.capacity()
        for (r in 0 until rowCount) {
            val pos = r * rowStride + rowStart
            if (pos + rowBytes > cap) return false
            b.position(pos)
            b.get(dst, r * dstStride, rowBytes)
        }
        return true
    }

    fun submit(hit: Hit) {
        synchronized(lock) {
            recent.addLast(hit)
            val cutoff = hit.tsMs - recentWindowMs
            while (true) {
                val first = recent.firstOrNull() ?: break
                if (first.tsMs < cutoff) recent.removeFirst() else break
            }
        }
        latest = hit
    }

    /** Most recent hit within [windowMs] before [nowMs], or null. */
    fun hitWithin(windowMs: Long, nowMs: Long): Hit? {
        synchronized(lock) {
            for (i in recent.indices.reversed()) {
                val h = recent[i]
                if (nowMs - h.tsMs > windowMs) break
                return h
            }
            return null
        }
    }
}