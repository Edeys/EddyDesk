package ai.muse.gadgeteverywhere

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.chaquo.python.Python
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Horizontal OLED Pomodoro Focus Timer for the Pixel 4 Eddy Desk Robot.
 * - Supports Focus (15/25/45/50m), Short/Long Break (5/15m), Pause/Resume, +5m extend
 * - Automatically silences non-urgent proactive voice interruptions during FOCUS and
 *   collects deferred alerts to summarize when the session finishes
 * - Announces session completion in EDDY'S REAL VOICE via LinkSession.stream_tts
 *   (no Google TTS) and updates DeskBoardStore
 */
object PomodoroTimer {
    enum class Phase { IDLE, FOCUS, BREAK, PAUSED }

    private const val TAG = "Pomodoro"
    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var phase: Phase = Phase.IDLE; private set
    @Volatile var resumePhase: Phase = Phase.FOCUS; private set
    @Volatile var totalSeconds: Int = 25 * 60; private set
    @Volatile var remainingSeconds: Int = 0; private set
    @Volatile var label: String = "Tập trung sâu"; private set
    @Volatile var cyclesCompleted: Int = 0; private set
    @Volatile private var endElapsedMs: Long = 0L
    @Volatile private var appCtx: Context? = null
    private val deferredLock = Any()
    private val deferredAlerts = mutableListOf<String>()

    private val ticker = object : Runnable {
        override fun run() {
            val cur = phase
            if (cur != Phase.FOCUS && cur != Phase.BREAK) return
            val leftMs = endElapsedMs - SystemClock.elapsedRealtime()
            val secs = ((leftMs + 999L) / 1000L).toInt().coerceAtLeast(0)
            remainingSeconds = secs
            notifyObservers()
            if (secs <= 0) {
                onPhaseComplete(cur)
            } else {
                main.postDelayed(this, 1000L)
            }
        }
    }

    fun observe(listener: () -> Unit) {
        observers.add(listener)
    }

    fun unobserve(listener: () -> Unit) {
        observers.remove(listener)
    }

    private fun notifyObservers() {
        main.post { observers.forEach { it() } }
    }

    fun isActive(): Boolean = phase != Phase.IDLE

    fun isFocusDnd(): Boolean = phase == Phase.FOCUS

    fun progress(): Float {
        if (totalSeconds <= 0) return 0f
        return ((totalSeconds - remainingSeconds).toFloat() / totalSeconds.toFloat()).coerceIn(0f, 1f)
    }

    fun formattedRemaining(): String {
        val s = remainingSeconds.coerceAtLeast(0)
        val mins = s / 60
        val secs = s % 60
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    fun deferredCount(): Int = synchronized(deferredLock) { deferredAlerts.size }

    fun recordDeferred(summary: String) {
        val clean = summary.trim()
        if (clean.isEmpty() || !isFocusDnd()) return
        synchronized(deferredLock) {
            if (deferredAlerts.size < 12) deferredAlerts.add(clean.take(120))
        }
        notifyObservers()
    }

    fun startFocus(context: Context, minutes: Int = 25, taskLabel: String = ""): JSONObject {
        val ctx = context.applicationContext
        appCtx = ctx
        val mins = minutes.coerceIn(1, 180)
        val cleanLabel = taskLabel.trim().ifBlank { "Tập trung sâu" }.take(64)
        synchronized(deferredLock) { deferredAlerts.clear() }
        phase = Phase.FOCUS
        resumePhase = Phase.FOCUS
        totalSeconds = mins * 60
        remainingSeconds = totalSeconds
        label = cleanLabel
        endElapsedMs = SystemClock.elapsedRealtime() + totalSeconds * 1000L
        RobotState.touchActivity()
        main.post {
            main.removeCallbacks(ticker)
            main.postDelayed(ticker, 1000L)
        }
        notifyObservers()
        Log.i(TAG, "Started FOCUS ${mins}m ($cleanLabel)")
        return statusJson()
    }

    fun startBreak(context: Context, minutes: Int = 5): JSONObject {
        val ctx = context.applicationContext
        appCtx = ctx
        val mins = minutes.coerceIn(1, 60)
        phase = Phase.BREAK
        resumePhase = Phase.BREAK
        totalSeconds = mins * 60
        remainingSeconds = totalSeconds
        label = "Nghỉ ngơi $mins phút"
        endElapsedMs = SystemClock.elapsedRealtime() + totalSeconds * 1000L
        RobotState.touchActivity()
        main.post {
            main.removeCallbacks(ticker)
            main.postDelayed(ticker, 1000L)
        }
        notifyObservers()
        Log.i(TAG, "Started BREAK ${mins}m")
        return statusJson()
    }

    fun pause(): JSONObject {
        if (phase == Phase.FOCUS || phase == Phase.BREAK) {
            resumePhase = phase
            val leftMs = (endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            remainingSeconds = ((leftMs + 999L) / 1000L).toInt()
            phase = Phase.PAUSED
            main.post { main.removeCallbacks(ticker) }
            notifyObservers()
        }
        return statusJson()
    }

    fun resume(): JSONObject {
        if (phase == Phase.PAUSED && remainingSeconds > 0) {
            phase = resumePhase
            endElapsedMs = SystemClock.elapsedRealtime() + remainingSeconds * 1000L
            main.post {
                main.removeCallbacks(ticker)
                main.postDelayed(ticker, 1000L)
            }
            notifyObservers()
        }
        return statusJson()
    }

    fun addMinutes(deltaMin: Int = 5): JSONObject {
        val addSec = deltaMin * 60
        if (phase != Phase.IDLE) {
            totalSeconds = (totalSeconds + addSec).coerceAtLeast(60)
            remainingSeconds = (remainingSeconds + addSec).coerceAtLeast(10)
            if (phase == Phase.FOCUS || phase == Phase.BREAK) {
                endElapsedMs = SystemClock.elapsedRealtime() + remainingSeconds * 1000L
            }
            notifyObservers()
        }
        return statusJson()
    }

    fun stop(): JSONObject {
        synchronized(deferredLock) { deferredAlerts.clear() }
        phase = Phase.IDLE
        remainingSeconds = 0
        main.post { main.removeCallbacks(ticker) }
        notifyObservers()
        Log.i(TAG, "Pomodoro stopped")
        return statusJson()
    }

    private fun onPhaseComplete(finished: Phase) {
        val ctx = appCtx ?: GadgetApplication.app
        val profile = DeskProfile.read(ctx)
        if (finished == Phase.FOCUS) {
            cyclesCompleted++
            val breakMins = if (cyclesCompleted % 4 == 0) maxOf(15, profile.breakMinutes) else profile.breakMinutes
            val deferred = synchronized(deferredLock) {
                val copy = deferredAlerts.toList()
                deferredAlerts.clear()
                copy
            }
            val doneMins = (totalSeconds / 60).coerceAtLeast(1)
            val deferNote = if (deferred.isNotEmpty()) {
                " Trong lúc tập trung có ${deferred.size} thông báo mới trên bảng Công việc."
            } else {
                ""
            }
            val spoken = "Hết $doneMins phút tập trung phiên số $cyclesCompleted rồi, ${profile.owner} ơi! Đứng dậy vươn vai uống ngụm nước nghỉ $breakMins phút nhé.$deferNote"
            RobotState.wakeScreen(ctx, 20_000L)
            RobotState.setFace(RobotState.Mood.HAPPY, "Hết phiên #$cyclesCompleted ($doneMins phút) — Nghỉ $breakMins phút!$deferNote", ttlMs = 25_000L)
            startBreak(ctx, breakMins)
            speakCompletion(ctx, spoken, "happy")
        } else {
            val spoken = "Hết giờ nghỉ rồi, ${profile.owner} ơi! Chạm nút Pomodoro hoặc gọi ${profile.robot} khi sẵn sàng vào phiên tập trung tiếp theo nhé."
            phase = Phase.IDLE
            remainingSeconds = 0
            RobotState.wakeScreen(ctx, 18_000L)
            RobotState.setFace(RobotState.Mood.IDLE, "Hết giờ nghỉ — sẵn sàng vào phiên tiếp theo!", ttlMs = 18_000L)
            notifyObservers()
            speakCompletion(ctx, spoken, "speaking")
        }
    }

    private fun speakCompletion(ctx: Context, text: String, mood: String) {
        if (CallSession.isLive() || !RobotState.eddyProactiveVoiceEnabled(ctx) || RobotState.isQuietHours()) return
        Thread({
            try {
                Startup.ensurePython(ctx)
                Python.getInstance().getModule("androidtv.proactive")
                    .callAttr("announce_sync", text, mood, true)
            } catch (e: Exception) {
                Log.w(TAG, "Pomodoro voice announce failed: ${e.javaClass.simpleName}")
            }
        }, "pomodoro-announce").start()
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("phase", phase.name.lowercase(Locale.US))
        .put("remaining_s", remainingSeconds)
        .put("total_s", totalSeconds)
        .put("remaining_text", formattedRemaining())
        .put("label", label)
        .put("cycles_completed", cyclesCompleted)
        .put("deferred_alerts", deferredCount())
}
