package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Shared live state for the Pixel 4 Landscape OLED Desk Robot & proactive Eddy watcher.
 * Safe to update from Python background threads; notifies UI observers on the main looper.
 */
object RobotState {
    enum class Mood {
        IDLE, HAPPY, LOVE, THINKING, LISTENING, SPEAKING, SAD, APPROVAL, SLEEP, SHY, DIZZY, SURPRISED;

        companion object {
            fun parse(raw: String?): Mood = when (raw?.trim()?.lowercase()) {
                "happy", "smile", "joy", "vui", "cuoi" -> HAPPY
                "love", "heart", "yeu", "tim" -> LOVE
                "thinking", "doubt", "working", "researching", "planning", "processing", "executing", "nghi" -> THINKING
                "listening", "listen", "nghe" -> LISTENING
                "speaking", "responding", "generating", "talking", "noi" -> SPEAKING
                "sad", "sweat", "buon", "cry" -> SAD
                "approval", "angry", "alert", "needs_approval", "warning", "warn", "duyet", "gian" -> APPROVAL
                "sleep", "sleepy", "night", "rest", "ngu" -> SLEEP
                "shy", "blush", "ngai" -> SHY
                "dizzy", "confused", "chongmat", "cool" -> DIZZY
                "surprised", "wow", "shocked", "ngacnhien", "wink" -> SURPRISED
                else -> IDLE
            }
        }
    }

    const val OFFICIAL_MUSE_PACKAGE = "com.facebook.aura"

    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private var resetRunnable: Runnable? = null

    @Volatile var mood: Mood = Mood.IDLE; private set
    @Volatile var subtitle: String = ""; private set
    @Volatile var lastReply: String = ""; private set
    data class Approval(
        val title: String,
        val text: String,
        val pcId: String,
        val expiresAt: Long,
        val alert: RobotNotificationListener.MuseAlert?,
        val needsReview: Boolean = false,
    ) {
        val explanation: String by lazy {
            val source = if (pcId.isEmpty()) "Thông báo Muse" else "Tab Muse trên PC"
            val risk = when {
                reviewOnly -> "Xem đầy đủ trong Muse trước khi quyết định."
                Regex("xóa|xoá|delete|remove|erase|destroy", RegexOption.IGNORE_CASE).containsMatchIn("$title $text") ->
                    "Có thể xóa dữ liệu. Kiểm tra đúng tệp hoặc mục cần xóa."
                Regex("gửi|chia sẻ|đăng|send|share|publish", RegexOption.IGNORE_CASE).containsMatchIn(text) ->
                    "Có thể gửi dữ liệu ra ngoài. Kiểm tra nội dung và người nhận."
                else -> "Chỉ cấp quyền lần này. Nếu chưa rõ phạm vi, xem trong Muse."
            }
            "$source · $risk"
        }
        val reviewOnly get() = needsReview || DeskPolicy.reviewInMuse("$title $text") || text.length > 400
    }
    @Volatile var approval: Approval? = null
        private set
    val approvalPending get() = approval != null
    val approvalText get() = approval?.text.orEmpty()
    val approvalTitle get() = approval?.title.orEmpty()
    val approvalPcId get() = approval?.pcId.orEmpty()
    private var deferredApproval: Approval? = null
    private var approvalSpeechJob = ""
    private val expireApproval = Runnable {
        val current = approval ?: return@Runnable
        if (current.pcId.isEmpty()) clearBanner(current)
    }
    @Volatile var lastInteractionMs: Long = SystemClock.elapsedRealtime(); private set
    @Volatile var lastEventMs: Long = 0L; private set
    @Volatile var batteryPct: Int = -1; private set
    @Volatile var batteryCharging: Boolean = false; private set
    @Volatile var batteryTempC: Float = 0f; private set
    @Volatile var thermalCoolDown: Boolean = false; private set
    @Volatile private var plugHighNotified: Boolean = false
    @Volatile private var plugLowNotified: Boolean = false
    @Volatile private var cachedProactiveSpeak: Boolean? = null
    @Volatile private var cachedEddyProactiveVoice: Boolean? = null
    @Volatile private var cachedProactiveAutoCall: Boolean? = null

    @Volatile private var cachedMicFilterMode: String? = null
    @Volatile private var cachedVipWatcher: Boolean? = null
    @Volatile private var cachedDailyBriefing: Boolean? = null

    /** Refreshes battery %, charging state, temperature (°C), thermal cool-down guard, and smart-plug charge-cycle events. */
    val onLowBattery get() = batteryPct in 0..20 && !batteryCharging
    @Volatile var batteryTrend = ""
        private set
    private var sampleTime = 0L
    private var sampleLevel = -1
    fun updateBattery(context: Context) {
        try {
            val intent = context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = if (level >= 0) (level * 100 / scale).coerceIn(0, 100) else -1
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            batteryPct = pct
            batteryCharging = plugged
            batteryTempC = tempC
            val elapsed = SystemClock.elapsedRealtime()
            if (plugged || pct < 0 || sampleLevel < 0 || pct > sampleLevel) {
                sampleTime = elapsed
                sampleLevel = if (plugged) -1 else pct
                batteryTrend = ""
            } else if (elapsed - sampleTime >= 30 * 60_000L) {
                batteryTrend = "−${sampleLevel - pct}% / ${(elapsed - sampleTime) / 60000} phút"
                sampleLevel = pct
                sampleTime = elapsed
            }
            thermalCoolDown = when {
                tempC >= 39.5f -> true
                tempC <= 37.8f -> false
                else -> thermalCoolDown
            }
            // Smart-plug 35% <-> 78% cycle events (consumed by Home Assistant / local automation scenes)
            if (pct >= 0) {
                if (plugged && pct >= 78 && !plugHighNotified) {
                    plugHighNotified = true
                    plugLowNotified = false
                    DeviceBridge.current?.emit(
                        "battery.charge_high",
                        JSONObject().put("percent", pct).put("temp_c", tempC.toDouble()).put("plugged", true),
                    )
                } else if (pct <= 72) {
                    plugHighNotified = false
                }
                if (!plugged && pct <= 35 && !plugLowNotified) {
                    plugLowNotified = true
                    plugHighNotified = false
                    DeviceBridge.current?.emit(
                        "battery.charge_low",
                        JSONObject().put("percent", pct).put("temp_c", tempC.toDouble()).put("plugged", false),
                    )
                } else if (pct >= 42) {
                    plugLowNotified = false
                }
            }
        } catch (_: Exception) {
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

    fun touchActivity() {
        lastInteractionMs = SystemClock.elapsedRealtime()
        notifyObservers()
    }

    fun proactiveSpeakEnabled(context: Context): Boolean {
        cachedProactiveSpeak?.let { return it }
        val value = try {
            AppSettings.read(context).optBoolean("proactive_speak", false)
        } catch (_: Exception) {
            false
        }
        cachedProactiveSpeak = value
        return value
    }

    fun setProactiveSpeakEnabled(context: Context, enabled: Boolean) {
        cachedProactiveSpeak = enabled
        try {
            val s = AppSettings.read(context).put("proactive_speak", enabled)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        notifyObservers()
    }

    fun eddyProactiveVoiceEnabled(context: Context): Boolean {
        cachedEddyProactiveVoice?.let { return it }
        val value = try {
            AppSettings.read(context).optBoolean("eddy_proactive_voice", false)
        } catch (_: Exception) {
            false
        }
        cachedEddyProactiveVoice = value
        return value
    }

    fun setEddyProactiveVoiceEnabled(context: Context, enabled: Boolean) {
        cachedEddyProactiveVoice = enabled
        try {
            val s = AppSettings.read(context).put("eddy_proactive_voice", enabled)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        notifyObservers()
    }

    fun proactiveAutoCallEnabled(context: Context): Boolean {
        cachedProactiveAutoCall?.let { return it }
        val value = try {
            AppSettings.read(context).optBoolean("proactive_auto_call", false)
        } catch (_: Exception) {
            false
        }
        cachedProactiveAutoCall = value
        return value
    }

    fun setProactiveAutoCallEnabled(context: Context, enabled: Boolean) {
        cachedProactiveAutoCall = enabled
        try {
            val s = AppSettings.read(context).put("proactive_auto_call", enabled)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        notifyObservers()
    }

    fun vipWatcherEnabled(context: Context): Boolean {
        cachedVipWatcher?.let { return it }
        val value = try {
            AppSettings.read(context).optBoolean("vip_watcher_enabled", false)
        } catch (_: Exception) {
            false
        }
        cachedVipWatcher = value
        return value
    }

    fun setVipWatcherEnabled(context: Context, enabled: Boolean) {
        cachedVipWatcher = enabled
        try {
            val s = AppSettings.read(context).put("vip_watcher_enabled", enabled)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        notifyObservers()
    }

    fun dailyBriefingEnabled(context: Context): Boolean {
        cachedDailyBriefing?.let { return it }
        val value = try {
            AppSettings.read(context).optBoolean("daily_briefing_enabled", false)
        } catch (_: Exception) {
            false
        }
        cachedDailyBriefing = value
        return value
    }

    fun setDailyBriefingEnabled(context: Context, enabled: Boolean) {
        cachedDailyBriefing = enabled
        try {
            val s = AppSettings.read(context).put("daily_briefing_enabled", enabled)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        notifyObservers()
    }

    fun todayDateKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    fun hasRunDailyBriefingToday(context: Context, kind: String): Boolean {
        val key = if (kind == "evening") "last_evening_brief_date" else "last_morning_brief_date"
        return try {
            AppSettings.read(context).optString(key, "") == todayDateKey()
        } catch (_: Exception) {
            false
        }
    }

    fun markDailyBriefingDone(context: Context, kind: String) {
        val key = if (kind == "evening") "last_evening_brief_date" else "last_morning_brief_date"
        try {
            val s = AppSettings.read(context).put(key, todayDateKey())
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
    }

    fun micFilterMode(context: Context): String {
        cachedMicFilterMode?.let { return it }
        val value = try {
            val raw = AppSettings.read(context).optString("mic_filter_mode_v2", "native").trim().lowercase()
            if (raw in listOf("native", "strict", "no_barge", "balanced")) raw else "native"
        } catch (_: Exception) {
            "native"
        }
        cachedMicFilterMode = value
        return value
    }

    fun setMicFilterMode(context: Context, mode: String): String {
        val clean = if (mode in listOf("native", "strict", "no_barge", "balanced")) mode else "native"
        cachedMicFilterMode = clean
        try {
            val s = AppSettings.read(context).put("mic_filter_mode_v2", clean)
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        Thread({ PythonCallEngine.setNoiseProfile(clean) }, "mic-filter-sync").start()
        notifyObservers()
        return clean
    }

    fun micFilterLabel(mode: String): String = when (mode) {
        "native" -> "Mic: Gốc Muse"
        "no_barge" -> "Mic: Cấm cắt"
        "balanced" -> "Mic: Vừa"
        else -> "Mic: Ngắt bằng giọng"
    }

    fun isQuietHours(): Boolean {
        val cal = Calendar.getInstance()
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        // Quiet hours: 23:00 -> 06:30 (visual face still wakes softly; TTS muted)
        return minutes >= 23 * 60 || minutes < 6 * 60 + 30
    }

    fun setFace(newMood: Mood, newSubtitle: String = "", ttlMs: Long = 0L) {
        main.post {
            if (approvalPending) return@post
            resetRunnable?.let { main.removeCallbacks(it) }
            resetRunnable = null
            mood = newMood
            subtitle = newSubtitle.take(280)
            lastInteractionMs = SystemClock.elapsedRealtime()
            lastEventMs = lastInteractionMs
            if (ttlMs > 0L && (subtitle.isNotEmpty() || newMood !in listOf(Mood.IDLE, Mood.SLEEP))) {
                val r = Runnable {
                    if (!approvalPending) {
                        mood = Mood.IDLE
                        subtitle = ""
                        notifyObservers()
                    }
                }
                resetRunnable = r
                main.postDelayed(r, ttlMs)
            }
            notifyObservers()
        }
    }

    /** A late callback may only clear the card which was on screen when it started. */
    fun clearBanner(expected: Approval? = approval) {
        main.post {
            if (approval !== expected) return@post
            resetRunnable?.let { main.removeCallbacks(it) }
            resetRunnable = null
            main.removeCallbacks(expireApproval)
            val dismissedPcId = approvalPcId
            approval = null
            stopApprovalSpeech()
            subtitle = ""
            mood = Mood.IDLE
            lastInteractionMs = SystemClock.elapsedRealtime()
            if (dismissedPcId.isNotEmpty()) PcApprovalBroker.onUiDismissed(dismissedPcId)
            val deferred = deferredApproval
            deferredApproval = null
            if (deferred != null && deferred.expiresAt > System.currentTimeMillis() &&
                deferred.alert != null && deferred.alert === RobotNotificationListener.latestMuseAlert) {
                displayApproval(deferred)
            } else {
                notifyObservers()
            }
        }
    }

    /** Both the OLED and the task page act on the card they actually rendered. */
    fun decide(context: Context, card: Approval, approve: Boolean, done: (Boolean, String) -> Unit) {
        if (context.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) {
            done(false, "Mở khóa thiết bị trước khi quyết định.")
            return
        }
        if (card.reviewOnly) {
            done(false, "Mở Muse để xem đầy đủ và xác nhận yêu cầu này.")
            return
        }
        if (card !== approval || card.expiresAt <= System.currentTimeMillis()) {
            done(false, "Thẻ đã đổi hoặc hết hạn")
            return
        }
        if (card.pcId.isNotEmpty()) {
            val result = PcApprovalBroker.resolveFromPixel(card.pcId, approve)
            val ok = result.optBoolean("ok")
            done(ok, if (ok) "Đã ghi nhận trên điện thoại" else result.optString("error", "Thẻ đã hết hạn"))
            return
        }
        // Only the exact notification action can decide this request.
        val ok = RobotNotificationListener.tryDirectAction(approve, card)
        val message = if (!ok) "Thẻ đã đổi hoặc hết hạn. Anh kiểm tra trong Muse nhé."
            else if (approve) "Đã gửi yêu cầu duyệt một lần" else "Đã gửi yêu cầu từ chối"
        clearBanner(card)
        if (ok) setFace(if (approve) Mood.HAPPY else Mood.IDLE, message, 4500L)
        done(ok, message)
    }

    fun notificationRemoved(alert: RobotNotificationListener.MuseAlert) {
        main.post {
            if (deferredApproval?.alert === alert) deferredApproval = null
            val current = approval
            if (current?.alert === alert) clearBanner(current)
        }
    }

    @Suppress("DEPRECATION")
    fun wakeScreen(context: Context, durationMs: Long = 8000L) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "muse:proactive_wake",
            )
            wl.acquire(durationMs)
        } catch (e: Exception) {
            Log.w("RobotState", "wakeScreen failed: ${e.javaClass.simpleName}")
        }
    }

    fun openOfficialMuse(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(OFFICIAL_MUSE_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openRobotFace(context: Context) {
        if (GadgetApplication.visibleActivity.get() == null && !Settings.canDrawOverlays(context)) return
        val intent = Intent(context, RobotFaceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    fun speakVietnamese(context: Context, text: String, force: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (MuseWork.mode != 0) return
        if (!force && (!proactiveSpeakEnabled(context) || isQuietHours() || CallSession.isLive())) return
        main.post {
            val media = DeviceBridge.current?.media ?: return@post
            try {
                media.speak(JSONObject().put("text", clean).put("language", "vi-VN").put("rate", 1.05))
            } catch (_: Exception) {
                try {
                    // Fallback to system default locale if vi-VN voice pack is missing
                    media.speak(JSONObject().put("text", clean).put("rate", 1.05))
                } catch (e: Exception) {
                    Log.w("RobotState", "TTS unavailable: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun stopApprovalSpeech() {
        if (approvalSpeechJob.isEmpty()) return
        DeviceBridge.current?.media?.let { media ->
            if (media.speechStatus().optString("job_id") == approvalSpeechJob) media.stopSpeech()
        }
        approvalSpeechJob = ""
    }

    fun speakApprovalPrompt(id: String, text: String) {
        main.post {
            if (MuseWork.mode == 2 || approvalPcId != id || CallSession.isActive() || isQuietHours() || PomodoroTimer.isFocusDnd()) return@post
            val media = DeviceBridge.current?.media ?: return@post
            try {
                val speech = media.speak(JSONObject().put("text", text).put("language", "vi-VN").put("rate", 1.05))
                approvalSpeechJob = speech.optString("job_id")
            } catch (_: Exception) {
                Log.w("RobotState", "Không có giọng đọc tiếng Việt cho thẻ duyệt")
            }
        }
    }

    /** Real-time approvals are transient. A board row must never masquerade as a live card. */
    fun showApproval(
        context: Context,
        title: String,
        text: String,
        pcId: String = "",
        expiresAt: Long = System.currentTimeMillis() + 120_000L,
        alert: RobotNotificationListener.MuseAlert? = null,
    ) {
        // A card belongs to exactly one live source.
        if (text.isBlank() || !((pcId.isNotBlank()) xor (alert != null))) return
        val card = Approval(
            title.trim().take(90), text.trim().take(401), pcId, expiresAt, alert,
            title.length > 90 || text.length > 401 || DeskPolicy.reviewInMuse(text),
        )
        val app = context.applicationContext
        main.post {
            if (card.expiresAt <= System.currentTimeMillis()) return@post
            if (pcId.isNotEmpty() && !PcApprovalBroker.isActive(pcId)) return@post
            if (alert != null && RobotNotificationListener.latestMuseAlert !== alert) return@post
            val current = approval
            if (current != null) {
                if (current.pcId.isNotEmpty() && pcId.isEmpty()) {
                    deferredApproval = card
                    return@post
                }
                if (current.pcId.isEmpty() && pcId.isNotEmpty()) deferredApproval = current
                if (current == card) return@post
            }
            displayApproval(card)
            wakeScreen(app, 15_000L)
            if (!CallSession.isLive() && GadgetApplication.visibleActivity.get() !is RobotFaceActivity) openRobotFace(app)
        }
    }

    private fun displayApproval(card: Approval) {
        resetRunnable?.let { main.removeCallbacks(it) }
        resetRunnable = null
        main.removeCallbacks(expireApproval)
        approval = card
        mood = Mood.APPROVAL
        subtitle = card.text
        lastInteractionMs = SystemClock.elapsedRealtime()
        lastEventMs = lastInteractionMs
        if (card.pcId.isEmpty()) {
            main.postDelayed(expireApproval, (card.expiresAt - System.currentTimeMillis()).coerceAtLeast(1L))
        }
        DeskReading.pauseForApproval()
        notifyObservers()
    }

    fun onMuseNotificationApproval(context: Context, alert: RobotNotificationListener.MuseAlert) {
        showApproval(
            context, alert.title.ifBlank { "Muse cần anh duyệt" }, alert.text, alert = alert,
            expiresAt = alert.postedAt + RobotNotificationListener.APPROVAL_TTL_MS,
        )
    }

    /** Called by DeviceBridge.onProactiveEvent from Python proactive watcher thread. */
    fun handleProactiveJson(context: Context, rawJson: String) {
        val obj = try { JSONObject(rawJson) } catch (_: Exception) { return }
        val kind = obj.optString("kind")
        when (kind) {
            "approval" -> return // Legacy watcher payloads have no live action.
            "status" -> {
                val m = Mood.parse(obj.optString("mood", "idle"))
                if (m == Mood.APPROVAL) return
                val text = obj.optString("text", "").trim()
                if (approvalPending || DeskReading.current.active || CallSession.isActive()) return
                if (PomodoroTimer.isFocusDnd() && !approvalPending) return
                if (m == Mood.IDLE) {
                    // Don't abruptly wipe a recent reply banner
                    if (SystemClock.elapsedRealtime() - lastEventMs > 8000L) {
                        setFace(Mood.IDLE, "")
                    }
                } else {
                    setFace(m, text, ttlMs = 45_000L)
                }
            }
            "reply" -> {
                val fullText = obj.optString("text", "").trim()
                val summary = obj.optString("summary", fullText).trim()
                if (obj.optBoolean("approval_hint", false)) return
                if (fullText.isEmpty()) return
                val msgId = obj.optString("message_id", "").trim()
                val actionable = obj.optBoolean("actionable", false)
                if (actionable && summary.isNotBlank()) {
                    DeskBoardStore.upsertTask(
                        context = context,
                        title = summary.take(88),
                        detail = fullText.take(400),
                        status = "done",
                        source = "notice",
                        id = if (msgId.isNotEmpty()) "msg_$msgId" else null,
                    )
                }
                if (MuseWork.mode != 0) return
                if (PomodoroTimer.isFocusDnd()) {
                    main.post { lastReply = fullText }
                    PomodoroTimer.recordDeferred(summary)
                    return
                }
                lastReply = fullText
                if (!approvalPending && !DeskReading.current.active && !CallSession.isActive()) {
                    setFace(Mood.SPEAKING, summary, ttlMs = 35_000L)
                    wakeScreen(context, 12_000L)
                    if (!eddyProactiveVoiceEnabled(context)) speakVietnamese(context, summary)
                }
            }
        }
    }
}
