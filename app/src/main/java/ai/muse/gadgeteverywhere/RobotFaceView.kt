package ai.muse.gadgeteverywhere

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** A landscape face, ambient clock and touch targets that move together on the OLED. */
class RobotFaceView(context: Context) : View(context) {
    var gestures: GestureDetector? = null
    var contentBottom: Int = 0
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        gestures?.onTouchEvent(event) ?: super.onTouchEvent(event)

    override fun performClick(): Boolean = super.performClick()

    private val sky = EddySky()
    private val profile = DeskProfile.read(context)
    private val nameCache = TextCache()

    private val keyguard: KeyguardManager? by lazy { context.getSystemService(KeyguardManager::class.java) }
    private var timeTop = -1f
    private var timeSize = 0f
    private var timeNight = false
    private var clockShader: LinearGradient? = null
    private val clockShaderMatrix = Matrix()
    private var cachedClockText = ""
    private var cachedClockPaintSize = -1f
    private var cachedClockPanel = -1f
    private var cachedColonIdx = -1
    private var cachedColonOffset = 0f
    private var cachedColonSpacing = 0f
    private var cachedEnergyPct = Int.MIN_VALUE
    private var cachedEnergyHot = false
    private var cachedEnergyTemp = Float.NaN
    private var cachedEnergyText = ""
    private var cachedEnergySize = -1f
    private var cachedEnergyWidth = 0f
    private var screenLocked = true
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF4F7FB.toInt()
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8C96A8.toInt()
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66CBD5E1
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val pomoTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pomoFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val briefBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val briefStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }
    private val briefHeaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val briefRowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private val rect = RectF()
    private val srcDst = RectF()
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateBuf = Date()
    private var lastClockAt = 0L
    private var cachedClock = ""
    private var cachedDateVi = ""

    private var lastBatteryAt = 0L
    private var briefDirty = true
    private val workBounds = RectF()
    private val workRows = RectF()
    private var showingMuse = false
    private var workText = emptyList<Pair<String, Int>>()
    private var nextWorkDraw = 0L
    private fun refreshWork() {
        val time = System.currentTimeMillis()
        val jobs = MuseWork.rows
        val queued = MuseWork.queuedIds
        val live = jobs.filter { (it.running && time - it.at < 24 * 3600_000L) || it.id in queued }
        val last = jobs.firstOrNull { (it.terminal || it.state == "answered") && time - it.at in 0..120_000L }
        screenLocked = keyguard?.isDeviceLocked == true
        val focus = live.firstOrNull { it.id == queued.firstOrNull() } ?: live.firstOrNull() ?: last
        if (focus == null) { workText = emptyList(); return }
        val seconds = ((time - focus.started) / 1000).coerceAtLeast(0)
        val timer = if (focus.running && focus.started > 0) "  ·  %02d:%02d".format(seconds / 60, seconds % 60) else ""
        val color = when {
            focus.running -> 0xFF78CCFF.toInt()
            focus.state in setOf("completed", "answered") -> 0xFF80E7BE.toInt()
            focus.state == "failed" -> 0xFFFF9494.toInt()
            else -> 0xFFFFCA79.toInt()
        }
        val lead = if (focus.position > 0) "Bài ${focus.position}" else "Muse"
        val status = focus.voice.ifBlank { focus.label }
        workText = listOf(
            "$lead · $status$timer" to color,
            (if (screenLocked) "Mở khóa để xem" else focus.result.ifBlank {
                if (focus.title.startsWith("Tác vụ Muse · ")) "Xem chi tiết" else focus.title
            }.take(140)) to 0xFFF2F7FC.toInt()
        )
    }
    private val noticesBounds = RectF()
    private val savedBounds = RectF()
    private val callBounds = RectF()
    private var statusAction = "call"

    fun shortcutAt(x: Float, y: Float): String? = when {
        noticesBounds.contains(x, y) -> "notices"
        savedBounds.contains(x, y) -> "saved"
        workRows.contains(x, y) && showingMuse -> "work"
        workBounds.contains(x, y) || workRows.contains(x, y) -> "open"
        callBounds.contains(x, y) -> statusAction
        else -> null
    }

    private var cachedOpenTasks: List<DeskBoardStore.TaskItem> = emptyList()
    private var cachedNoticeCount = 0
    private var cachedSavedCount = 0
    private var cachedOpenText = "0"
    private var cachedNoticeText = "0"
    private var cachedSavedText = "0"
    private val spaces = Regex("\\s+")

    private class TextCache {
        var raw = ""
        var maxW = -1
        var size = -1f
        var out = ""
        var width = 0f
    }
    private val headingCache = TextCache()
    private val labelCache = TextCache()
    private val hintCache = TextCache()
    private val leadCache = TextCache()
    private val subCache = TextCache()

    fun refreshBriefNow() {
        briefDirty = true
        invalidate()
    }

    // Crossfade transition state between 3D emotion renders
    private var displayedKey = "eddy_idle"
    private var prevKey: String? = null
    private var transitionStartAt = 0L
    private val transitionDurMs = 340L

    // Cached unit-radius radial aura shader keyed only by accent RGB (zero per-frame allocations)
    private var cachedAuraAccent = 0
    private var cachedAuraShader: RadialGradient? = null

    // Hardware VSYNC-locked animation pacing via Choreographer
    private var frameTimeNs = System.nanoTime()
    private var lastDrawNs = 0L
    private var frameScheduled = false
    private val choreographer: Choreographer? by lazy {
        runCatching { Choreographer.getInstance() }.getOrNull()
    }

    private fun currentFrameIntervalNs(): Long {
        val nowUptime = SystemClock.uptimeMillis()
        val transitioning = transitionStartAt > 0L && (nowUptime - transitionStartAt) < transitionDurMs
        return frameIntervalNsFor(
            transitioning = transitioning,
            liveCall = CallSession.isLive(),
            approvalPending = RobotState.approvalPending,
            readingLink = MuseWork.readingLink,
            thermalCoolDown = RobotState.thermalCoolDown,
            lowBattery = RobotState.onLowBattery,
            sleeping = RobotState.mood == RobotState.Mood.SLEEP,
            charging = RobotState.batteryCharging,
            idleMs = SystemClock.elapsedRealtime() - RobotState.lastInteractionMs,
        )
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            if (!isAttachedToWindow || windowVisibility != VISIBLE) return
            val minInterval = currentFrameIntervalNs()
            // 2ms tolerance locks cleanly to exact VSYNC multiples (60/90/30/20fps) without judder.
            if (minInterval == 0L || frameTimeNanos - lastDrawNs >= minInterval - 2_000_000L) {
                frameTimeNs = frameTimeNanos
                lastDrawNs = frameTimeNanos
                invalidate()
            }
            scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (frameScheduled || !isAttachedToWindow || windowVisibility != VISIBLE) return
        val c = choreographer ?: return
        frameScheduled = true
        c.postFrameCallback(frameCallback)
    }

    private fun stopFrames() {
        if (!frameScheduled) return
        frameScheduled = false
        choreographer?.removeFrameCallback(frameCallback)
    }

    companion object {
        internal const val INTERVAL_FULL_VSYNC_NS = 0L
        internal const val INTERVAL_30FPS_NS = 32_000_000L
        internal const val INTERVAL_THERMAL_NS = 48_000_000L

        internal fun frameIntervalNsFor(
            transitioning: Boolean,
            liveCall: Boolean,
            approvalPending: Boolean,
            readingLink: Boolean,
            thermalCoolDown: Boolean,
            lowBattery: Boolean,
            sleeping: Boolean,
            charging: Boolean,
            idleMs: Long,
        ): Long = when {
            transitioning || liveCall || approvalPending || readingLink -> INTERVAL_FULL_VSYNC_NS
            thermalCoolDown -> INTERVAL_THERMAL_NS
            lowBattery -> INTERVAL_30FPS_NS
            sleeping -> INTERVAL_30FPS_NS
            !charging && idleMs > 180_000L -> INTERVAL_30FPS_NS
            else -> INTERVAL_FULL_VSYNC_NS
        }

        private val cache = ConcurrentHashMap<String, Bitmap>()
        private val loader = Executors.newSingleThreadExecutor()
        @Volatile private var preloadStarted = false

        private val ALL_KEYS = listOf(
            "eddy_idle",
            "eddy_listening",
            "eddy_thinking",
            "eddy_speaking",
            "eddy_happy",
            "eddy_love",
            "eddy_approval",
            "eddy_sleep",
        )

        fun preload(context: Context) {
            if (preloadStarted) return
            preloadStarted = true
            val app = context.applicationContext
            loader.execute {
                for (key in ALL_KEYS) {
                    if (cache.containsKey(key)) continue
                    try {
                        app.assets.open("eddy_avatar/$key.webp").use { stream ->
                            val opts = BitmapFactory.Options().apply {
                                inPreferredConfig = Bitmap.Config.ARGB_8888
                            }
                            BitmapFactory.decodeStream(stream, null, opts)?.let { bmp ->
                                cache[key] = bmp
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        preload(context)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        stopFrames()
        frameTimeNs = System.nanoTime()
        lastDrawNs = 0L
        scheduleFrame()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        stopFrames()
        if (visibility == VISIBLE && isAttachedToWindow) {
            frameTimeNs = System.nanoTime()
            lastDrawNs = 0L
            scheduleFrame()
        }
    }

    override fun onDetachedFromWindow() {
        stopFrames()
        sky.release()
        super.onDetachedFromWindow()
    }

    private fun assetKeyFor(mood: RobotState.Mood): String = when (mood) {
        RobotState.Mood.LISTENING, RobotState.Mood.SURPRISED -> "eddy_listening"
        RobotState.Mood.THINKING, RobotState.Mood.DIZZY -> "eddy_thinking"
        RobotState.Mood.SPEAKING -> "eddy_speaking"
        RobotState.Mood.HAPPY -> "eddy_happy"
        RobotState.Mood.LOVE, RobotState.Mood.SHY -> "eddy_love"
        RobotState.Mood.APPROVAL, RobotState.Mood.SAD -> "eddy_approval"
        RobotState.Mood.SLEEP -> "eddy_sleep"
        RobotState.Mood.IDLE -> "eddy_idle"
    }

    private fun moodAccentColor(mood: RobotState.Mood): Int = when (mood) {
        RobotState.Mood.IDLE -> 0xFF38BDF8.toInt()
        RobotState.Mood.LISTENING, RobotState.Mood.SURPRISED -> 0xFF2DD4BF.toInt()
        RobotState.Mood.THINKING, RobotState.Mood.DIZZY -> 0xFFA78BFA.toInt()
        RobotState.Mood.SPEAKING -> 0xFF60A5FA.toInt()
        RobotState.Mood.HAPPY -> 0xFF4ADE80.toInt()
        RobotState.Mood.LOVE, RobotState.Mood.SHY -> 0xFFF472B6.toInt()
        RobotState.Mood.APPROVAL, RobotState.Mood.SAD -> 0xFFFBBF24.toInt()
        RobotState.Mood.SLEEP -> 0xFF7398F4.toInt()
    }

    private fun refreshTelemetry(now: Long) {
        if (now - lastClockAt >= 1000L || cachedClock.isEmpty()) {
            lastClockAt = now
            val ms = System.currentTimeMillis()
            dateBuf.time = ms
            cachedClock = clockFmt.format(dateBuf)
            val cal = Calendar.getInstance()
            val dow = when (cal.get(Calendar.DAY_OF_WEEK)) {
                Calendar.MONDAY -> "Thứ Hai"
                Calendar.TUESDAY -> "Thứ Ba"
                Calendar.WEDNESDAY -> "Thứ Tư"
                Calendar.THURSDAY -> "Thứ Năm"
                Calendar.FRIDAY -> "Thứ Sáu"
                Calendar.SATURDAY -> "Thứ Bảy"
                else -> "Chủ Nhật"
            }
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val month = cal.get(Calendar.MONTH) + 1
            cachedDateVi = "$dow, $day tháng $month"
        }
        if (now - lastBatteryAt >= 15_000L || RobotState.batteryPct < 0) {
            lastBatteryAt = now
            RobotState.updateBattery(context)
        }
        if (briefDirty) {
            briefDirty = false
            cachedOpenTasks = DeskBoardStore.listTasks(context, "open")
            cachedNoticeCount = DeskBoardStore.newNoticeCount(context)
            cachedSavedCount = DeskBoardStore.listTasks(context, "saved").size
            cachedOpenText = cachedOpenTasks.size.toString()
            cachedNoticeText = cachedNoticeCount.toString()
            cachedSavedText = cachedSavedCount.toString()
        }
    }

    private fun ellipsizeCached(cache: TextCache, text: String, paint: Paint, maxWidth: Float): String {
        val maxW = maxWidth.toInt()
        if (cache.raw == text && cache.maxW == maxW && cache.size == paint.textSize) return cache.out
        val out = ellipsizeToWidth(text, paint, maxWidth)
        cache.raw = text
        cache.maxW = maxW
        cache.size = paint.textSize
        cache.out = out
        cache.width = if (out.isEmpty()) 0f else paint.measureText(out)
        return out
    }

    private fun ellipsizeToWidth(text: String, paint: Paint, maxWidth: Float): String {
        val clean = text.replace('\n', ' ').replace(spaces, " ").trim()
        if (clean.isEmpty() || maxWidth <= 20f) return ""
        if (paint.measureText(clean) <= maxWidth) return clean
        val ellipsis = "…"
        val ellW = paint.measureText(ellipsis)
        val count = paint.breakText(clean, true, (maxWidth - ellW).coerceAtLeast(10f), null)
        return clean.take(count.coerceAtLeast(1)).trimEnd() + ellipsis
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val w = width.toFloat()
        val compact = contentBottom in 1 until height
        val h = if (compact) contentBottom.toFloat() else height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        refreshTelemetry(now)

        val liveCall = CallSession.isLive()
        val callState = CallSession.state
        val pomoPhase = PomodoroTimer.phase
        val pomoActive = pomoPhase != PomodoroTimer.Phase.IDLE
        val mood = when {
            RobotState.approvalPending -> RobotState.Mood.APPROVAL
            liveCall && callState == "speaking" -> RobotState.Mood.SPEAKING
            liveCall && callState == "thinking" -> RobotState.Mood.THINKING
            liveCall -> RobotState.Mood.LISTENING
            MuseWork.readingLink -> RobotState.Mood.SPEAKING
            pomoPhase == PomodoroTimer.Phase.FOCUS -> RobotState.Mood.THINKING
            pomoPhase == PomodoroTimer.Phase.BREAK -> RobotState.Mood.HAPPY
            else -> RobotState.mood
        }

        val wantedKey = assetKeyFor(mood)
        if (wantedKey != displayedKey) {
            prevKey = displayedKey
            displayedKey = wantedKey
            transitionStartAt = now
        }

        val tSec = frameTimeNs / 1_000_000_000.0
        val accent = when {
            !liveCall && !RobotState.approvalPending && pomoPhase == PomodoroTimer.Phase.FOCUS -> 0xFFFB7185.toInt()
            !liveCall && !RobotState.approvalPending && pomoPhase == PomodoroTimer.Phase.BREAK -> 0xFF4ADE80.toInt()
            !liveCall && !RobotState.approvalPending && pomoPhase == PomodoroTimer.Phase.PAUSED -> 0xFF94A3B8.toInt()
            else -> moodAccentColor(mood)
        }
        val ar = Color.red(accent)
        val ag = Color.green(accent)
        val ab = Color.blue(accent)

        // Slow Lissajous OLED burn-in shift
        val shiftX = (sin(tSec * (2.0 * PI / 75.0)) * min(w * 0.012f, 22f)).toFloat()
        val shiftY = (cos(tSec * (2.0 * PI / 57.0)) * min(h * 0.014f, 14f)).toFloat()

        // --- LEFT STAGE: 3D PIXAR EDDY CHARACTER ---
        val robotCx = w * 0.261f + shiftX
        val robotCy = h * 0.472f + shiftY
        val voiceAmp = if (liveCall) CallSession.level().coerceIn(0f, 1f) else 0f

        // Organic floating + breathing + subtle tilt physics
        val floatSpeed = when (mood) {
            RobotState.Mood.HAPPY, RobotState.Mood.LOVE -> 3.0
            RobotState.Mood.SPEAKING -> 2.6
            RobotState.Mood.SLEEP -> 1.0
            else -> 1.85
        }
        val floatAmp = when (mood) {
            RobotState.Mood.HAPPY -> h * 0.022f
            RobotState.Mood.SLEEP -> h * 0.008f
            else -> h * 0.014f
        }
        val floatY = (sin(tSec * floatSpeed) * floatAmp).toFloat()
        val breathScale = 1f + (sin(tSec * floatSpeed) * 0.014f).toFloat() + voiceAmp * 0.025f
        val swayDeg = when (mood) {
            RobotState.Mood.HAPPY, RobotState.Mood.LOVE -> (sin(tSec * 2.4) * 2.8).toFloat()
            RobotState.Mood.SPEAKING -> (sin(tSec * 3.1) * 2.0).toFloat()
            RobotState.Mood.SLEEP -> (sin(tSec * 0.8) * 0.7).toFloat()
            else -> (sin(tSec * 1.15) * 1.35).toFloat()
        }

        // Pop spring on emotion transition
        val transFrac = if (transitionStartAt > 0L) {
            ((now - transitionStartAt).toFloat() / transitionDurMs).coerceIn(0f, 1f)
        } else {
            1f
        }
        val ease = transFrac * transFrac * (3f - 2f * transFrac)
        val popScale = if (transFrac < 1f) 0.965f + 0.035f * ease + sin(transFrac * PI).toFloat() * 0.018f else 1f

        sky.draw(canvas,robotCx,robotCy,min(w*.49f,h)/1000f,tSec,mood==RobotState.Mood.SLEEP,accent,voiceAmp)
        val auraRadius = min(w * 0.27f, h * 0.50f) * (1f + 0.06f * sin(tSec * 2.0).toFloat() + voiceAmp * 0.14f)
        val auraAlpha = when {
            mood == RobotState.Mood.SLEEP -> 24
            liveCall -> (54 + (voiceAmp * 46).toInt()).coerceIn(48, 100)
            mood == RobotState.Mood.APPROVAL -> (48 + (28 * abs(sin(tSec * 4.0))).toInt())
            else -> 40
        }
        if (cachedAuraShader == null || cachedAuraAccent != accent) {
            cachedAuraAccent = accent
            cachedAuraShader = RadialGradient(
                0f,
                0f,
                1f,
                intArrayOf(Color.argb(255, ar, ag, ab), Color.argb(85, ar, ag, ab), Color.TRANSPARENT),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        val rAura = auraRadius.coerceAtLeast(1f)
        canvas.save()
        canvas.translate(robotCx, robotCy + floatY * 0.5f)
        canvas.scale(rAura, rAura)
        auraPaint.shader = cachedAuraShader
        auraPaint.alpha = auraAlpha
        canvas.drawCircle(0f, 0f, 1f, auraPaint)
        canvas.restore()

        // 2. Render 3D Pixar Eddy with silky crossfade
        val drawSize = min(w * 0.435f, h * 0.86f)
        val half = drawSize / 2f
        val curBmp = cache[displayedKey] ?: cache["eddy_idle"]
        val prevBmp = prevKey?.let { cache[it] }

        canvas.save()
        canvas.translate(robotCx, robotCy + floatY)
        canvas.rotate(swayDeg)
        canvas.scale(breathScale * popScale, breathScale * popScale)
        srcDst.set(-half, -half, half, half)

        if (prevBmp != null && transFrac < 1f) {
            bitmapPaint.alpha = ((1f - ease) * 255f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(prevBmp, null, srcDst, bitmapPaint)
        }
        if (curBmp != null) {
            bitmapPaint.alpha = if (prevBmp != null && transFrac < 1f) {
                (ease * 255f).toInt().coerceIn(0, 255)
            } else {
                if (mood == RobotState.Mood.SLEEP) 215 else 255
            }
            canvas.drawBitmap(curBmp, null, srcDst, bitmapPaint)
        }
        bitmapPaint.alpha = 255
        canvas.restore()

        // 3. Live Voice Equalizer Strip cleanly under Eddy while actively listening/speaking
        if (liveCall || mood == RobotState.Mood.SPEAKING) {
            val eqY = h * 0.905f + shiftY * 0.4f
            val amp = if (liveCall) voiceAmp.coerceIn(0.16f, 1f) else 0.58f
            val bars = 11
            val barW = (w * 0.0045f).coerceIn(7f, 12f)
            val gap = barW * 2.1f
            val startX = robotCx - (bars - 1) * gap / 2f
            eqPaint.color = Color.argb(220, ar, ag, ab)
            for (i in 0 until bars) {
                val dist = abs(i - bars / 2).toFloat() / (bars / 2f)
                val weight = 1f - dist * 0.65f
                val wave = 0.35f + 0.65f * abs(sin(tSec * 9.5 + i * 0.72).toFloat())
                val bh = (h * 0.012f) + (h * 0.055f * amp * weight * wave)
                val bx = startX + i * gap
                rect.set(bx - barW / 2f, eqY - bh / 2f, bx + barW / 2f, eqY + bh / 2f)
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, eqPaint)
            }
        }

        // Right side stays on a fixed grid as the portrait changes expression.
        workBounds.setEmpty()
        workRows.setEmpty()
        noticesBounds.setEmpty()
        savedBounds.setEmpty()
        callBounds.setEmpty()
        val rest = mood == RobotState.Mood.SLEEP
        val overlay = compact || liveCall || RobotState.approvalPending || DeskReading.current.active || RobotState.subtitle.isNotBlank()
        val shortcuts = !rest && !overlay && !pomoActive
        val conn = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
        val online = conn == "connected"
        val wake = WakeWord.isListening()
        val micMuted = WakeWord.isMuted()
        val right = w * .941f + shiftX * .55f
        val left = w * .529f + shiftX * .55f
        val panel = right - left
        val unit = min(if (compact) h*1.22f else h, panel * 1.19f)
        val tint = when {
            !online -> 0xFFFFB567.toInt()
            micMuted && !liveCall && !RobotState.approvalPending -> 0xFFFFCA79.toInt()
            rest -> 0xFF96BDFB.toInt()
            mood == RobotState.Mood.IDLE -> 0xFF76E2F2.toInt()
            else -> accent
        }
        val mainInk = if (rest) 0xFFABBCD6.toInt() else 0xFFECF4FF.toInt()
        val muted = if (rest) 0xFF8295B3.toInt() else 0xFF9BACCA.toInt()
        val top = h * (if (compact) .14f else .103f) + shiftY
        val side = w * .065f + shiftX
        sky.icon(canvas,"eddy",side,top,.060f*unit,tint)
        pillTextPaint.color = mainInk
        pillTextPaint.textSize = unit*.042f
        canvas.drawText(ellipsizeCached(nameCache, profile.robot, pillTextPaint, panel * .75f),side+unit*.046f,top+.014f*unit,pillTextPaint)

        val pct = RobotState.batteryPct
        val hot = RobotState.thermalCoolDown || RobotState.batteryTempC >= 41.5f
        val chargeColor = when {
            pct in 0..15 || hot -> 0xFFFF917B.toInt()
            RobotState.batteryCharging && !rest -> 0xFF83E2C2.toInt()
            else -> muted
        }
        val battery = unit*.047f
        val bx = right-battery
        val by = top-battery*.24f
        pillStrokePaint.strokeWidth = unit*.0024f
        pillStrokePaint.color = chargeColor
        canvas.drawRoundRect(bx,by,right,by+battery*.48f,unit*.006f,unit*.006f,pillStrokePaint)
        dotPaint.color = chargeColor
        canvas.drawRoundRect(right+unit*.003f,by+battery*.13f,right+unit*.006f,by+battery*.35f,2f,2f,dotPaint)
        if (pct > 0) {
            val x = bx + battery*.08f
            canvas.drawRoundRect(x,by+battery*.08f,x+battery*.84f*pct/100f,by+battery*.40f,3f,3f,dotPaint)
        }
        metaPaint.textSize = unit*.031f
        metaPaint.color = if (hot) chargeColor else muted
        if (pct != cachedEnergyPct || hot != cachedEnergyHot || RobotState.batteryTempC != cachedEnergyTemp ||
            metaPaint.textSize != cachedEnergySize) {
            cachedEnergyPct = pct
            cachedEnergyHot = hot
            cachedEnergyTemp = RobotState.batteryTempC
            cachedEnergySize = metaPaint.textSize
            cachedEnergyText = if (pct < 0) "" else if (hot) "$pct%  ·  ${RobotState.batteryTempC}°C" else "$pct%"
            cachedEnergyWidth = metaPaint.measureText(cachedEnergyText)
        }
        val energyX = bx - unit*.014f - cachedEnergyWidth
        canvas.drawText(cachedEnergyText,energyX,top+unit*.011f,metaPaint)
        if (RobotState.batteryCharging) sky.icon(canvas,"bolt",energyX-unit*.022f,top,unit*.036f,chargeColor)

        val dateY = (if (compact) .224f else if (rest) .264f else .165f)*h + shiftY
        val baseBaseline = (if (compact) .572f else if (rest) .555f else .445f)*h
        val baseline = baseBaseline + shiftY
        val statusY = (if (compact) .795f else if (rest) .704f else .583f)*h + shiftY
        datePaint.color = muted
        datePaint.textSize = unit*.043f
        val heading = if (pomoActive && !liveCall) {
            val label = PomodoroTimer.label.ifBlank { "Pomodoro" }
            "$cachedClock  ·  $label"
        } else cachedDateVi
        val headingMaxW = if (rest) panel else panel - battery - unit*.014f - cachedEnergyWidth - unit*.05f
        canvas.drawText(ellipsizeCached(headingCache,heading,datePaint,headingMaxW),
            left+unit*.009f,dateY,datePaint)
        val time = if (pomoActive && !liveCall) PomodoroTimer.formattedRemaining() else cachedClock
        val targetClockSize = unit*.318f
        if (time != cachedClockText || targetClockSize != cachedClockPaintSize || panel != cachedClockPanel) {
            cachedClockText = time
            cachedClockPaintSize = targetClockSize
            cachedClockPanel = panel
            clockPaint.textSize = targetClockSize
            val natural = clockPaint.measureText(time)
            if (natural > panel) clockPaint.textSize *= panel/natural
            val cIdx = time.indexOf(':')
            cachedColonIdx = if (cIdx > 0 && time.lastIndexOf(':') == cIdx) cIdx else -1
            if (cachedColonIdx > 0) {
                cachedColonOffset = clockPaint.measureText(time,0,cachedColonIdx)
                cachedColonSpacing = clockPaint.measureText(":")
            }
        }
        if (timeTop != baseBaseline || timeNight != rest || timeSize != clockPaint.textSize || clockShader == null) {
            timeTop = baseBaseline
            timeNight = rest
            timeSize = clockPaint.textSize
            clockShader = LinearGradient(0f,timeTop-timeSize*.73f,0f,timeTop+timeSize*.06f,
                if (rest) 0xFFC1D4F5.toInt() else 0xFFF5FBFF.toInt(),
                if (rest) 0xFF7193CA.toInt() else 0xFF9BBDF4.toInt(),Shader.TileMode.CLAMP)
            clockPaint.shader = clockShader
        }
        clockShader?.let {
            clockShaderMatrix.setTranslate(0f, shiftY)
            it.setLocalMatrix(clockShaderMatrix)
        }
        if (cachedColonIdx > 0) {
            val colonX = left + cachedColonOffset
            canvas.drawText(time,0,cachedColonIdx,left,baseline,clockPaint)
            canvas.drawText(time,cachedColonIdx+1,time.length,colonX+cachedColonSpacing,baseline,clockPaint)
            dotPaint.color=tint
            dotPaint.alpha=(198 + 40*sin(tSec*2.15)).toInt()
            val size=clockPaint.textSize
            canvas.drawCircle(colonX+cachedColonSpacing/2f,baseline-size*.50f,size*.040f,dotPaint)
            canvas.drawCircle(colonX+cachedColonSpacing/2f,baseline-size*.21f,size*.040f,dotPaint)
        } else canvas.drawText(time,left,baseline,clockPaint)
        if (pomoActive && !liveCall) {
            val y = baseline+unit*.037f
            val rh = unit*.008f
            pomoTrackPaint.color=0xFF172237.toInt()
            pomoFillPaint.color=tint
            canvas.drawRoundRect(left,y,right,y+rh,rh,rh,pomoTrackPaint)
            canvas.drawRoundRect(left,y,left+panel*PomodoroTimer.progress().coerceIn(.01f,1f),y+rh,rh,rh,pomoFillPaint)
        }

        val label = when {
            RobotState.approvalPending -> "Chờ phê duyệt"
            liveCall && callState=="speaking" -> "${profile.robot} đang nói"
            liveCall && callState=="thinking" -> "${profile.robot} đang nghĩ…"
            liveCall && callState=="connecting" -> "Đang kết nối…"
            liveCall -> "Đang lắng nghe"
            MuseWork.readingLink -> "Đang đọc kết quả"
            DeskReading.current.active -> DeskReading.current.label()
            !online -> if (conn=="unpaired") "Chưa ghép với Muse" else "Đang kết nối Muse…"
            micMuted -> "Đang tắt mic"
            pomoPhase == PomodoroTimer.Phase.FOCUS -> "Đang tập trung"
            pomoPhase == PomodoroTimer.Phase.BREAK -> "Đến giờ nghỉ"
            pomoPhase == PomodoroTimer.Phase.PAUSED -> "Đã tạm dừng"
            rest -> "Đang nghỉ"
            compact -> if (wake) "Hey Eddy" else "${profile.robot} sẵn sàng"
            mood == RobotState.Mood.SPEAKING -> "${profile.robot} đang nói"
            mood == RobotState.Mood.THINKING -> "Đang xử lý…"
            wake -> "Hey Eddy"
            else -> "Chạm để gọi"
        }
        val hint = when {
            !online -> "Link đang chờ sẽ được giữ lại"
            RobotState.approvalPending -> "Kiểm tra yêu cầu bên dưới"
            liveCall && callState=="speaking" -> "Chạm hoặc bấm Volume để ngắt lời"
            liveCall -> "Đang trong cuộc gọi"
            MuseWork.readingLink -> if (wake) "Gọi Hey Eddy để hỏi thêm" else "Chờ đọc xong để hỏi thêm"
            micMuted -> "Còn ${WakeWord.muteRemainingMinutes()} phút · Chạm để bật lại"
            hot -> "Đã giảm sáng để làm mát"
            pomoActive -> "Phiên ${PomodoroTimer.cyclesCompleted+1}  ·  ${PomodoroTimer.deferredCount()} tin chờ"
            MuseWork.mode != 0 -> "Chế độ ${MuseWork.modeName.lowercase()}"
            rest && wake -> "Gọi “Hey Eddy” khi cần"
            wake -> "Đang chờ gọi"
            else -> WakeWord.pauseReason(context).ifBlank { "Đã kết nối Muse" }
        }
        val gx = left+unit*.048f
        val radius = unit*.046f
        pillBgPaint.color = (tint and 0x00ffffff) or 0x20000000
        canvas.drawCircle(gx,statusY,radius,pillBgPaint)
        if (rest) sky.icon(canvas,"moon",gx,statusY,unit*.051f,tint) else {
            dotPaint.color = tint
            val waveActive = liveCall || MuseWork.readingLink || (wake && !micMuted)
            for (i in -2..2) {
                val halfBar = if (waveActive) {
                    val phase = tSec*(if (liveCall || MuseWork.readingLink) 8.0 else 2.6)+i*1.4
                    unit * (.006f + (.012f+voiceAmp*.01f) * (.5f+.5f*sin(phase).toFloat()) + if (i==0) .005f else 0f)
                } else {
                    unit * .0035f
                }
                val x = gx+unit*i*.011f
                canvas.drawRoundRect(x-unit*.0029f,statusY-halfBar,x+unit*.0029f,statusY+halfBar,4f,4f,dotPaint)
            }
        }
        val tx = gx+unit*.075f
        val statusTextW = panel - unit*.123f
        pillTextPaint.textSize=unit*.042f
        pillTextPaint.color=mainInk
        canvas.drawText(ellipsizeCached(labelCache,label,pillTextPaint,statusTextW),tx,statusY-unit*.005f,pillTextPaint)
        metaPaint.textSize=unit*.031f
        metaPaint.color=muted
        canvas.drawText(ellipsizeCached(hintCache,hint,metaPaint,statusTextW),tx,statusY+unit*.037f,metaPaint)
        if (shortcuts && online) {
            statusAction = if (micMuted) "unmute" else "call"
            callBounds.set(left,statusY-unit*.071f,right,statusY+unit*.071f)
            sky.icon(canvas,"chevron",right-unit*.024f,statusY,unit*.038f,muted)
        }

        if (!shortcuts || !profile.showTasks) return
        val y = h*.70f+shiftY
        val barH = h*.132f
        val part = panel/3f
        val cy = y+barH/2f
        workBounds.set(left,y,left+part,y+barH)
        noticesBounds.set(left+part,y,left+2f*part,y+barH)
        savedBounds.set(left+2f*part,y,right,y+barH)
        briefBgPaint.color=0xFF0C1423.toInt()
        briefStrokePaint.color=0xFF1D3049.toInt()
        briefStrokePaint.strokeWidth=unit*.0015f
        canvas.drawRoundRect(left,y,right,y+barH,unit*.036f,unit*.036f,briefBgPaint)
        canvas.drawRoundRect(left,y,right,y+barH,unit*.036f,unit*.036f,briefStrokePaint)
        canvas.drawLine(left+part,cy-barH*.23f,left+part,cy+barH*.23f,briefStrokePaint)
        canvas.drawLine(right-part,cy-barH*.23f,right-part,cy+barH*.23f,briefStrokePaint)
        fun shortcut(bounds: RectF, icon: String, name: String, countText: String, tone: Int) {
            sky.icon(canvas,icon,bounds.left+part*.20f,cy,unit*.047f,tone)
            briefHeaderPaint.color=mainInk
            briefHeaderPaint.textSize=unit*.036f
            val x = bounds.left+part*.36f
            canvas.drawText(countText,x,cy-unit*.002f,briefHeaderPaint)
            briefRowPaint.textSize=unit*.028f
            briefRowPaint.color=muted
            canvas.drawText(name,x,cy+unit*.034f,briefRowPaint)
        }
        shortcut(workBounds,"tasks","Việc",cachedOpenText,0xFF80C4FF.toInt())
        shortcut(noticesBounds,"bell","Tin báo",cachedNoticeText,0xFFFFC384.toInt())
        shortcut(savedBounds,"saved","Đọc sau",cachedSavedText,0xFF80EBC9.toInt())

        if (SystemClock.elapsedRealtime() >= nextWorkDraw) {
            nextWorkDraw=SystemClock.elapsedRealtime()+1000L
            refreshWork()
        }
        val active = workText.firstOrNull()
        val task = cachedOpenTasks.firstOrNull()
        showingMuse = active != null || task == null
        workRows.set(left,y+barH,right,y+barH+h*.135f)
        val lineY=workRows.centerY()
        val lead = active?.first ?: if (task == null) "Việc Muse" else "Tiếp theo"
        briefHeaderPaint.textSize=unit*.029f
        briefHeaderPaint.color=active?.second ?: tint
        val start = left+unit*.012f
        val compactLead = ellipsizeCached(leadCache,lead,briefHeaderPaint,panel*.60f)
        canvas.drawText(compactLead,start,lineY+unit*.010f,briefHeaderPaint)
        val infoX=start+leadCache.width+unit*.024f
        val subMaxW = panel - unit*.012f - leadCache.width - unit*.024f - unit*.06f
        briefRowPaint.textSize=unit*.029f
        briefRowPaint.color=muted
        val sub=workText.getOrNull(1)?.first ?: if (task==null) "Xem lịch sử" else if (screenLocked) "Mở khóa để xem" else task.title
        canvas.drawText(ellipsizeCached(subCache,sub,briefRowPaint,subMaxW),infoX,lineY+unit*.010f,briefRowPaint)
        sky.icon(canvas,"chevron",right-unit*.023f,lineY,unit*.035f,muted)
    }
}
