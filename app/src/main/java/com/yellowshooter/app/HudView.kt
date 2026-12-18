package com.yellowshooter.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * All dynamic HUD rendering: reticle + vest lock indicator, virtual pistol
 * (recoil/muzzle flash), kill feed, floating texts, death overlay,
 * match-over banner and practice-mode targets. Drives itself with a
 * Choreographer frame callback while the activity is resumed.
 */
class HudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs), Choreographer.FrameCallback {

    companion object {
        const val COLOR_YELLOW = 0xFFFFD400.toInt()
        const val COLOR_RED = 0xFFE53935.toInt()
        const val COLOR_GREEN = 0xFF66BB6A.toInt()
        const val COLOR_SOFT_WHITE = 0x99FFFFFF.toInt()
        private const val FEED_LIFE_MS = 4600L
        private const val FLOAT_LIFE_MS = 1100L
        private const val ANN_LIFE_MS = 1600L
    }

    // ---- state set by the activity ----
    var detector: VestDetector? = null
    var practiceMode = false
    var radarEnabled = false
    var onFireRequested: (() -> Unit)? = null
    var matchOverProvider: (() -> String?)? = null

    var deathKillerName: String? = null
        private set
    var deathUntilTs: Long = 0L
        private set

    // ---- animation state ----
    private var recoilK = 0f
    private var flashK = 0f
    private var hitMarkerK = 0f
    private var lastFrameNanos = 0L
    private var loopRunning = false

    private data class FeedItem(val text: String, val ts: Long, val color: Int)
    private data class FloatItem(val text: String, val ts: Long, val color: Int)

    private val feed = ArrayDeque<FeedItem>()
    private val floats = ArrayList<FloatItem>()

    private var annText: String? = null
    private var annTs = 0L
    private var annColor = COLOR_YELLOW

    // ---- practice targets ----
    data class PTarget(
        var x: Float, var y: Float, var w: Float, var h: Float,
        var vx: Float, var color: VestColor,
    )

    private val targets = ArrayList<PTarget>()

    // ---- reticle (draggable in practice mode) ----
    private var reticleUserX = -1f
    private var reticleUserY = -1f
    private val reticleCenter = PointF()
    private var downX = 0f
    private var downY = 0f
    private var downTs = 0L
    private var moved = false

    // ---- paints / scratch ----
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val feedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.RIGHT
    }
    private val pistolBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF37474F.toInt() }
    private val pistolDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1C262B.toInt() }
    private val pistolGripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF455A64.toInt() }
    private val pistolAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_YELLOW }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gripPath = Path()
    private val arrowPath = Path()
    private val tmpRect = RectF()
    private val dashEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)

    // ================================================================ API

    fun startLoop() {
        if (loopRunning) return
        loopRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stopLoop() {
        loopRunning = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    fun triggerShot() {
        recoilK = 1f
        flashK = 1f
        invalidate()
    }

    fun showHitMarker() {
        hitMarkerK = 1f
        invalidate()
    }

    fun addFeed(text: String, color: Int) {
        feed.addLast(FeedItem(text, SystemClock.elapsedRealtime(), color))
        while (feed.size > 5) feed.removeFirst()
        invalidate()
    }

    fun floatText(text: String, color: Int) {
        floats.add(FloatItem(text, SystemClock.elapsedRealtime(), color))
        while (floats.size > 3) floats.removeAt(0)
        invalidate()
    }

    /** Big center-screen announcement (DOUBLE KILL, FIRST BLOOD, ...). */
    fun announce(text: String, color: Int = COLOR_YELLOW) {
        annText = text
        annTs = SystemClock.elapsedRealtime()
        annColor = color
        invalidate()
    }

    fun setDeath(killerName: String, untilTs: Long) {
        deathKillerName = killerName
        deathUntilTs = untilTs
        invalidate()
    }

    fun clearDeath() {
        deathKillerName = null
        deathUntilTs = 0L
        invalidate()
    }

    fun reticleRadiusPx(): Float = 0.15f * min(width, height).toFloat()

    fun reticleCenterScreen(): PointF {
        if (practiceMode && reticleUserX >= 0f) {
            reticleCenter.set(reticleUserX, reticleUserY)
        } else {
            reticleCenter.set(width / 2f, height / 2f)
        }
        return reticleCenter
    }

    fun targetAt(px: Float, py: Float): PTarget? {
        for (t in targets) {
            if (px >= t.x - 10f && px <= t.x + t.w + 10f &&
                py >= t.y - 10f && py <= t.y + t.h + 10f
            ) return t
        }
        return null
    }

    fun respawnTarget(t: PTarget) {
        randomizeTarget(t)
        invalidate()
    }

    // =========================================================== frame loop

    override fun doFrame(frameTimeNanos: Long) {
        if (!loopRunning) return
        val dt = if (lastFrameNanos == 0L) 0f else (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
        lastFrameNanos = frameTimeNanos
        val dtc = min(dt, 0.05f)

        recoilK = max(0f, recoilK - dtc / 0.18f)
        flashK = max(0f, flashK - dtc / 0.10f)
        hitMarkerK = max(0f, hitMarkerK - dtc / 0.30f)

        val now = SystemClock.elapsedRealtime()
        while (feed.isNotEmpty() && now - feed.first().ts > FEED_LIFE_MS) feed.removeFirst()
        floats.removeAll { now - it.ts > FLOAT_LIFE_MS }

        if (practiceMode) {
            ensureTargets()
            for (t in targets) {
                t.x += t.vx * dtc
                if (t.x < 12f) {
                    t.x = 12f
                    t.vx = abs(t.vx)
                }
                if (t.x > width - t.w - 12f) {
                    t.x = width - t.w - 12f
                    t.vx = -abs(t.vx)
                }
            }
        }

        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    // =============================================================== drawing

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        paint.style = Paint.Style.FILL
        paint.pathEffect = null
        val now = SystemClock.elapsedRealtime()

        if (practiceMode) {
            for (t in targets) drawTarget(canvas, t)
        }

        drawReticle(canvas, now)
        if (!practiceMode || cameraBehindHud) drawPistol(canvas)
        drawHitMarker(canvas)
        drawFeed(canvas, now)
        drawFloats(canvas, now)
        drawRadar(canvas)
        drawAnnouncement(canvas, now)
        drawHints(canvas)
        drawDeathOverlay(canvas, now)
        drawMatchOver(canvas)
    }

    /** Ally radar (team mode): bottom-left, up = current aim direction. */
    private fun drawRadar(canvas: Canvas) {
        if (!radarEnabled) return
        val r = min(width, height) * 0.13f
        if (r <= 0f) return
        val cx = 20f + r
        val cy = height - 30f - r

        // background + rings
        paint.pathEffect = null
        paint.style = Paint.Style.FILL
        paint.color = 0x88101418.toInt()
        canvas.drawCircle(cx, cy, r, paint)
        strokePaint.color = 0x55FFFFFF
        strokePaint.strokeWidth = 2f
        canvas.drawCircle(cx, cy, r, strokePaint)
        canvas.drawCircle(cx, cy, r * 0.5f, strokePaint)

        // view cone (up = where the camera aims)
        val halfFovDeg = Math.toDegrees((RadarMath.DEFAULT_H_FOV_RAD / 2f).toDouble()).toFloat()
        paint.color = 0x22FFFFFF
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -90f - halfFovDeg, 2f * halfFovDeg, true, paint)

        // player arrow
        paint.color = COLOR_GREEN
        arrowPath.reset()
        arrowPath.moveTo(cx, cy - 9f)
        arrowPath.lineTo(cx + 7f, cy + 8f)
        arrowPath.lineTo(cx - 7f, cy + 8f)
        arrowPath.close()
        canvas.drawPath(arrowPath, paint)

        // ally contacts
        val contacts = detector?.allySnapshot ?: emptyList()
        val maxR = r - 10f
        for (c in contacts) {
            val frac = (c.distanceM / RadarMath.MAX_RANGE_M).coerceIn(0f, 1f)
            val rr = frac * maxR
            val x = cx + sin(c.bearingRad) * rr
            val y = cy - cos(c.bearingRad) * rr
            paint.color = COLOR_RED
            canvas.drawCircle(x, y, 6.5f, paint)
            strokePaint.color = 0x88FF8A80.toInt()
            strokePaint.strokeWidth = 2f
            canvas.drawCircle(x, y, 10f, strokePaint)
        }

        // label
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 12f * d
        textPaint.color = 0xCCFFFFFF.toInt()
        val label = if (contacts.isEmpty()) "RADAR: BRAK KONTAKTU"
        else "RADAR: ${contacts.size} SOJUSZNICZNYCH"
        canvas.drawText(label, cx, cy + r + 16f * d, textPaint)
    }

    private fun drawAnnouncement(canvas: Canvas, now: Long) {
        val t = annText ?: return
        val age = now - annTs
        if (age > ANN_LIFE_MS) {
            annText = null
            return
        }
        val alpha = when {
            age < 150 -> (age / 150f * 255).toInt()
            else -> {
                val fade = ((ANN_LIFE_MS - age).toFloat() / (ANN_LIFE_MS * 0.35f)).coerceIn(0f, 1f)
                (fade * 255).toInt()
            }
        }.coerceIn(0, 255)
        val pop = 1f + 0.25f * max(0f, 1f - age / 200f)
        textPaint.textSize = 42f * d * pop
        textPaint.color = (alpha shl 24) or (annColor and 0xFFFFFF)
        canvas.drawText(t, width / 2f, height * 0.30f, textPaint)
    }

    /** Practice mode may run without camera; pistol is drawn only over camera or in MP. */
    var cameraBehindHud: Boolean = true

    private fun drawReticle(canvas: Canvas, now: Long) {
        val c = reticleCenterScreen()
        val r = reticleRadiusPx()
        val latest = detector?.latest
        val locked = latest != null && now - latest.tsMs < 220
        val color = when {
            !locked -> COLOR_SOFT_WHITE
            latest!!.color == VestColor.YELLOW -> COLOR_YELLOW
            else -> COLOR_RED
        }

        strokePaint.color = color
        strokePaint.strokeWidth = if (locked) 6f else 3.5f
        paint.pathEffect = null
        canvas.drawCircle(c.x, c.y, r, strokePaint)
        // ticks
        for (i in 0..3) {
            val ang = Math.PI / 2 * i
            val dx = cos(ang).toFloat()
            val dy = sin(ang).toFloat()
            canvas.drawLine(c.x + dx * (r + 8f), c.y + dy * (r + 8f),
                c.x + dx * (r + 26f), c.y + dy * (r + 26f), strokePaint)
        }
        // center dot
        paint.color = color
        canvas.drawCircle(c.x, c.y, 4f, paint)

        if (locked) {
            // dashed box around the detected vest
            paint.style = Paint.Style.STROKE
            paint.pathEffect = dashEffect
            paint.strokeWidth = 3f
            val hx = latest!!.cxScreen
            val hy = latest.cyScreen
            canvas.drawRect(hx - 64f, hy - 84f, hx + 64f, hy + 84f, paint)
            paint.pathEffect = null
            // LOCK label
            textPaint.textSize = 16f * d
            textPaint.color = color
            canvas.drawText("LOCK", c.x, c.y + r + 34f * d, textPaint)
        }
    }

    private fun drawHitMarker(canvas: Canvas) {
        if (hitMarkerK <= 0f) return
        val c = reticleCenterScreen()
        val r = reticleRadiusPx()
        val a = (hitMarkerK * 255).toInt().coerceIn(0, 255)
        strokePaint.color = (a shl 24) or 0xFFFFFF
        strokePaint.strokeWidth = 5f
        val inner = r * 0.45f
        val outer = r * 0.85f
        for (i in 0..3) {
            val ang = Math.PI / 4 + Math.PI / 2 * i
            val dx = cos(ang).toFloat()
            val dy = sin(ang).toFloat()
            canvas.drawLine(c.x + dx * inner, c.y + dy * inner,
                c.x + dx * outer, c.y + dy * outer, strokePaint)
        }
    }

    private fun drawPistol(canvas: Canvas) {
        val s = height / 620f
        if (s <= 0f) return
        canvas.save()
        canvas.translate(width * 0.64f, height * 1.02f)
        canvas.scale(s, s)
        // recoil: rotate around the grip base, kick up
        canvas.translate(0f, 90f)
        canvas.rotate(-8f * recoilK)
        canvas.translate(0f, -90f)
        canvas.translate(0f, 16f * recoilK)

        // slide
        tmpRect.set(-38f, -292f, 34f, -172f)
        canvas.drawRoundRect(tmpRect, 12f, 12f, pistolBodyPaint)
        // slide serrations
        strokePaint.color = 0xFF1C262B.toInt()
        strokePaint.strokeWidth = 4f
        for (i in 0..3) {
            val x = 12f + i * 6f
            canvas.drawLine(x, -284f, x, -186f, strokePaint)
        }
        // yellow accent stripe
        tmpRect.set(-38f, -198f, 34f, -184f)
        canvas.drawRect(tmpRect, pistolAccentPaint)
        // front sight
        tmpRect.set(-10f, -304f, 6f, -292f)
        canvas.drawRect(tmpRect, pistolDarkPaint)
        // muzzle
        canvas.drawCircle(-2f, -286f, 9f, pistolDarkPaint)
        // frame
        tmpRect.set(-32f, -172f, 26f, -96f)
        canvas.drawRoundRect(tmpRect, 8f, 8f, pistolDarkPaint)
        // trigger guard + trigger
        strokePaint.strokeWidth = 9f
        canvas.drawCircle(0f, -62f, 24f, strokePaint)
        tmpRect.set(-6f, -76f, 6f, -50f)
        canvas.drawRect(tmpRect, pistolBodyPaint)
        // grip
        gripPath.reset()
        gripPath.moveTo(-26f, -100f)
        gripPath.lineTo(24f, -92f)
        gripPath.lineTo(50f, 84f)
        gripPath.lineTo(-4f, 96f)
        gripPath.close()
        canvas.drawPath(gripPath, pistolGripPaint)
        // grip texture
        strokePaint.color = 0xFF37474F.toInt()
        strokePaint.strokeWidth = 3f
        for (i in 0..3) {
            val y = -60f + i * 34f
            canvas.drawLine(-14f + i * 6f, y, 26f + i * 6f, y + 8f, strokePaint)
        }

        // muzzle flash
        if (flashK > 0f) {
            val a = (flashK * 255).toInt().coerceIn(0, 255)
            flashPaint.color = (a shl 24) or 0xFFC400
            val outer = 18f + 42f * flashK
            val inner = outer * 0.45f
            val path = Path()
            val spikes = 8
            for (i in 0 until spikes * 2) {
                val ang = Math.PI * i / spikes
                val rr = if (i % 2 == 0) outer else inner
                val x = -2f + (rr * cos(ang)).toFloat()
                val y = -318f + (rr * sin(ang)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            canvas.drawPath(path, flashPaint)
            flashPaint.color = (min(a, 200) shl 24) or 0xFFFFFF
            canvas.drawCircle(-2f, -318f, outer * 0.35f, flashPaint)
        }
        canvas.restore()
    }

    private fun drawFeed(canvas: Canvas, now: Long) {
        if (feed.isEmpty()) return
        feedPaint.textSize = 15f * d
        var y = 76f * d
        for (item in feed) {
            val age = now - item.ts
            val alpha = when {
                age < 200 -> (age / 200f * 255).toInt()
                age > FEED_LIFE_MS - 600 -> ((FEED_LIFE_MS - age) / 600f * 255).toInt().coerceAtLeast(0)
                else -> 255
            }
            val slide = if (age < 200) (1f - age / 200f) * 80f else 0f
            feedPaint.color = (alpha.coerceIn(0, 255) shl 24) or (item.color and 0xFFFFFF)
            canvas.drawText(item.text, (width - 24f * d + slide), y, feedPaint)
            y += 24f * d
        }
    }

    private fun drawFloats(canvas: Canvas, now: Long) {
        if (floats.isEmpty()) return
        textPaint.textSize = 26f * d
        val baseY = height * 0.36f
        for ((i, item) in floats.withIndex()) {
            val progress = ((now - item.ts).toFloat() / FLOAT_LIFE_MS).coerceIn(0f, 1f)
            val alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)
            textPaint.color = (alpha shl 24) or (item.color and 0xFFFFFF)
            canvas.drawText(item.text, width / 2f, baseY + i * 34f * d - 60f * d * progress, textPaint)
        }
    }

    private fun drawHints(canvas: Canvas) {
        textPaint.textSize = 13f * d
        textPaint.color = 0x66FFFFFF
        val hint = if (practiceMode) {
            "Przeciągnij palcem = celowanie · Stuknij / ODPAL = strzał"
        } else {
            "Celuj aparatem na kamizelkę · Stuknij = strzał · ŻÓŁTA = wróg, CZERWONA = sojusznik"
        }
        canvas.drawText(hint, width / 2f, height - 14f * d, textPaint)
    }

    private fun drawDeathOverlay(canvas: Canvas, now: Long) {
        if (deathUntilTs <= now) return
        val remainMs = deathUntilTs - now
        val remainS = (remainMs + 999) / 1000
        canvas.drawColor(0x66B71C1C)
        textPaint.textSize = 38f * d
        textPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawText("ZOSTAŁEŚ WYELIMINOWANY", width / 2f, height * 0.38f, textPaint)
        textPaint.textSize = 22f * d
        textPaint.color = 0xDDFFFFFF.toInt()
        deathKillerName?.let { canvas.drawText("Zabił: $it", width / 2f, height * 0.38f + 40f * d, textPaint) }
        textPaint.textSize = 30f * d
        textPaint.color = COLOR_YELLOW
        canvas.drawText("Odrodzenie za ${remainS}s", width / 2f, height * 0.38f + 96f * d, textPaint)
    }

    private fun drawMatchOver(canvas: Canvas) {
        val banner = matchOverProvider?.invoke() ?: return
        paint.pathEffect = null
        paint.style = Paint.Style.FILL
        tmpRect.set(width * 0.14f, height * 0.08f, width * 0.86f, height * 0.20f)
        paint.color = 0xAA000000.toInt()
        canvas.drawRoundRect(tmpRect, 18f, 18f, paint)
        textPaint.textSize = 22f * d
        textPaint.color = COLOR_YELLOW
        val lines = banner.split("\n")
        var y = height * 0.08f + 34f * d
        for (line in lines) {
            canvas.drawText(line, width / 2f, y, textPaint)
            y += 30f * d
        }
        textPaint.textSize = 14f * d
        textPaint.color = 0xAAFFFFFF.toInt()
        canvas.drawText("Restart: menu (≡)", width / 2f, y + 6f * d, textPaint)
    }

    private fun drawTarget(canvas: Canvas, t: PTarget) {
        // head
        paint.color = 0xFF90A4AE.toInt()
        canvas.drawCircle(t.x + t.w / 2, t.y - t.h * 0.10f, t.w * 0.24f, paint)
        // torso (vest)
        paint.color = if (t.color == VestColor.YELLOW) COLOR_YELLOW else COLOR_RED
        tmpRect.set(t.x, t.y, t.x + t.w, t.y + t.h)
        canvas.drawRoundRect(tmpRect, 14f, 14f, paint)
        // straps
        paint.color = 0x55000000
        canvas.drawRect(t.x + t.w * 0.26f, t.y, t.x + t.w * 0.36f, t.y + t.h, paint)
        canvas.drawRect(t.x + t.w * 0.64f, t.y, t.x + t.w * 0.74f, t.y + t.h, paint)
        // reflective bands
        paint.color = 0xB0FFFFFF.toInt()
        canvas.drawRect(t.x, t.y + t.h * 0.60f, t.x + t.w, t.y + t.h * 0.68f, paint)
        canvas.drawRect(t.x, t.y + t.h * 0.78f, t.x + t.w, t.y + t.h * 0.86f, paint)
    }

    // ============================================================== practice

    private fun ensureTargets() {
        while (targets.size < 4) {
            val t = PTarget(0f, 0f, 0f, 0f, 0f, VestColor.YELLOW)
            randomizeTarget(t)
            targets.add(t)
        }
    }

    private fun randomizeTarget(t: PTarget) {
        val mh = min(width, height).toFloat()
        t.h = mh * 0.30f
        t.w = t.h * 0.62f
        t.x = 16f + Random.nextFloat() * max(1f, width - t.w - 32f)
        t.y = height * 0.14f + Random.nextFloat() * height * 0.44f
        val speed = (0.10f + Random.nextFloat() * 0.16f) * width
        t.vx = if (Random.nextBoolean()) speed else -speed
        t.color = if (Random.nextFloat() < 0.72f) VestColor.YELLOW else VestColor.RED
    }

    // ================================================================= touch

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = SystemClock.elapsedRealtime()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTs = now
                moved = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (practiceMode) {
                    val r = reticleRadiusPx()
                    reticleUserX = event.x.coerceIn(r, (width - r).toFloat())
                    reticleUserY = event.y.coerceIn(r, (height - r).toFloat())
                    if (abs(event.x - downX) > 14f || abs(event.y - downY) > 14f) moved = true
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!moved && now - downTs < 400) onFireRequested?.invoke()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                moved = true
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}