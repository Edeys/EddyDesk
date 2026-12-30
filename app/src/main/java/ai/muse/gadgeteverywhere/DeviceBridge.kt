// Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.SpeechRecognizer
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Native capability adapter. Python calls on workers; Android objects live on main. */
class DeviceBridge(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val tv = TvControl(app)
    private val events = ConcurrentLinkedQueue<JSONObject>()
    val media = NativeMedia(app) { type, data -> emit(type, data) }
    private val sensors = SensorHub(app) { type, data -> emit(type, data) }
    @Volatile var connection = JSONObject().put("state", "starting")
        private set
    var screen = JSONObject().put("state", "hidden")
    var museScreen: java.lang.ref.WeakReference<MuseScreen> = java.lang.ref.WeakReference(null)
    @Volatile private var closed = false

    init { current = this }

    companion object {
        private val COMPONENT = Regex("([A-Za-z0-9_.]{1,256})/(\\.?[A-Za-z0-9_.$]{1,256})")
        // The bridge holds only application context and is cleared on service stop.
        @android.annotation.SuppressLint("StaticFieldLeak")
        @Volatile var current: DeviceBridge? = null
            private set

        fun workspaceFile(context: Context, value: String): File {
            require(value.isNotBlank() && !value.contains('\u0000')) { "workspace path is required" }
            val root = File(context.filesDir, "workspace").canonicalFile.apply { mkdirs() }
            val source = File(value).let { if (it.isAbsolute) it else File(root, value) }
            val result = source.canonicalFile
            require(result.path.startsWith(root.path + File.separator)) { "path is outside the workspace" }
            require(result.relativeTo(root).invariantSeparatorsPath.split('/').none { it.startsWith('.') }) { "reserved workspace path" }
            return result
        }

        fun resourceUri(context: Context, value: String): Uri {
            if (value.startsWith("http://") || value.startsWith("https://")) {
                val uri = Uri.parse(value)
                require(!uri.host.isNullOrEmpty() && uri.userInfo == null && value.length <= 4096) { "invalid media URL" }
                return uri
            }
            require(!value.contains("://")) { "only HTTP(S) or workspace files are supported" }
            val file = workspaceFile(context, value)
            require(file.isFile) { "workspace file does not exist" }
            return Uri.fromFile(file)
        }
    }

    fun settings(): String = AppSettings.read(app).toString()
    fun deviceModel(): TvResult = tv.deviceModel()
    fun uptimeSeconds(): TvResult = tv.uptimeSeconds()
    fun deviceIp(): TvResult = tv.deviceIp()
    fun launch(target: String): TvResult = onMain { tv.launch(target) }

    fun updateState(json: String) {
        if (closed) return
        connection = JSONObject(json)
        val state = connection.optString("state", "starting")
        main.post {
            if (closed || current !== this) return@post
            if (state != "connected") MuseWork.disconnect(clear = state == "unpaired") else MuseWork.reconnected()
            GadgetService.connectionChanged(state)
        }
    }

    fun workStreamEnded() {
        main.post { if (current === this) MuseWork.disconnect() }
    }

    /** Receives SDK task events and non-interactive reminders. */
    fun onProactiveEvent(json: String) {
        if (closed) return
        val event = JSONObject(json)
        if (event.optString("kind") in setOf("work", "work_detail", "work_answer")) {
            main.post { if (!closed && current === this) MuseWork.event(event) }
        } else RobotState.handleProactiveJson(app, json)
    }

    /** Called by Python proactive engine once Eddy's real-voice MP3 is downloaded via LinkSession.stream_tts. */
    fun playEddyVoice(path: String, summary: String, moodName: String = "speaking") {
        playEddyVoiceInternal(path, summary, moodName, openCallAfter = false)
    }

    /** Plays Eddy's real-voice MP3 briefing, then immediately hands off to a live 2-way voice call on Pixel 4! */
    fun playEddyVoiceThenCall(path: String, summary: String, moodName: String = "speaking") {
        playEddyVoiceInternal(path, summary, moodName, openCallAfter = true)
    }

    fun playDailyBriefing(path: String, summary: String, moodName: String, kind: String, allowCall: Boolean) {
        require(kind == "morning" || kind == "evening")
        playEddyVoiceInternal(path, summary, moodName, allowCall) {
            RobotState.markDailyBriefingDone(app, kind)
        }
    }

    private fun playEddyVoiceInternal(path: String, summary: String, moodName: String, openCallAfter: Boolean,
                                      onPlayed: (() -> Unit)? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { playEddyVoiceInternal(path, summary, moodName, openCallAfter, onPlayed) }
            return
        }
        if (closed || MuseWork.mode != 0 || CallSession.isActive() || DeskReading.current.active || MuseWork.readingLink ||
            (RobotState.approvalPending && moodName != "approval")) {
            java.io.File(path).delete()
            return
        }
        val mood = RobotState.Mood.parse(moodName)
        RobotState.wakeScreen(app, 25_000L)
        if (!RobotState.approvalPending) {
            RobotState.setFace(mood, summary.take(260), ttlMs = 40_000L)
        }
        val onDone: (() -> Unit)? = if (openCallAfter) {
            {
                if (shouldAutoOpenCall() && connection.optString("state") == "connected") {
                    RobotState.wakeScreen(app, 20_000L)
                    RobotState.openRobotFace(app)
                    CallSession.start(app, video = false, proactiveGreeting = false)
                }
            }
        } else {
            null
        }
        media.playVoiceClip(path, onEnded = onDone, onPlayed = onPlayed)
    }

    /** Lets Python proactive engine check whether a live voice call, Pomodoro focus DND, or quiet hours apply. */
    fun canSpeakProactively(): Boolean {
        if (closed || MuseWork.mode != 0 || MuseWork.readingLink || WakeWord.isMuted()) return false
        if (CallSession.isActive() || DeskReading.current.active || RobotState.approvalPcId.isNotEmpty()) return false
        if (PomodoroTimer.isFocusDnd()) return false
        if (!RobotState.eddyProactiveVoiceEnabled(app)) return false
        return !RobotState.isQuietHours()
    }

    /** True when Eddy may automatically open a 2-way voice call right after asking a proactive question. */
    fun shouldAutoOpenCall(): Boolean {
        if (!canSpeakProactively() || RobotState.approvalPending) return false
        return RobotState.proactiveAutoCallEnabled(app) && CallSession.permissionCheck(app) &&
            !app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked
    }

    fun emit(type: String, data: JSONObject, notify: Boolean = false) {
        if (!closed && events.size < 100) events.add(JSONObject().put("type", type).put("data", data).apply { if (notify) put("notify", true) })
    }
    fun drainEvents(): String {
        val result = JSONArray()
        while (true) result.put(events.poll() ?: break)
        return result.toString()
    }

    private fun <T> onMain(action: () -> T): T {
        check(!closed) { "native runtime stopped" }
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val task = FutureTask { check(!closed) { "native runtime stopped" }; action() }
        main.post(task)
        return try { task.get(8, TimeUnit.SECONDS) } catch (e: Exception) {
            task.cancel(false)
            throw e
        }
    }

    fun canPresent(): Boolean = GadgetApplication.visibleActivity.get() != null || Settings.canDrawOverlays(app)

    private fun open(activity: Class<out Activity>, request: JSONObject? = null) {
        require(canPresent()) { "Open the app or grant overlay access to show this screen" }
        app.startActivity(Intent(app, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply { request?.let { putExtra("request", it.toString()) } })
    }

    fun invoke(command: String, paramsJson: String): String = try {
        val params = JSONObject(paramsJson)
        if (command in setOf("robot.snap", "robot.watch", "robot.record_video", "robot.who_is_there")) {
            check(AppSettings.read(app).optBoolean("remote_camera", false)) {
                "Enable remote camera in EddyDesk privacy settings on this phone first"
            }
            check(!app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) { "Unlock this device first" }
        }
        if (command.startsWith("phone.") && command != "phone.status") {
            check(AppSettings.read(app).optBoolean("remote_phone", false)) {
                "Enable phone controls in EddyDesk privacy settings on this phone first"
            }
            check(!app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) { "Unlock this device first" }
        }
        val payload = when (command) {
            "cast.discover" -> CastDiscovery.discover(app)
            "vision.analyze" -> vision(params)
            // On the caller's worker: the Hey Muse row loads a library the first time.
            "doctor.android" -> JSONObject().put("checks", Doctor.androidChecks(app))
            "sensors.read" -> {
                onMain { sensors.sample() }
                Thread.sleep(350)
                onMain { sensors.snapshot() }
            }
            "phone.status" -> RobotAccessibilityService.status(app)
            "phone.read_screen" -> RobotAccessibilityService.readScreen(
                maxNodes = params.optInt("max_nodes", 80),
                includeAll = params.optBoolean("include_all", false),
            )
            "phone.screenshot" -> RobotAccessibilityService.screenshotWithSom(
                context = app,
                annotate = params.optBoolean("annotate", true),
                maxElements = params.optInt("max_elements", 50),
            )
            "phone.click_id" -> RobotAccessibilityService.clickId(
                id = params.getInt("id"),
                longPress = params.optBoolean("long_press", false),
                verifyWaitMs = params.optLong("verify_wait_ms", 350L),
            )
            "phone.type_id" -> RobotAccessibilityService.typeId(
                context = app,
                id = params.getInt("id"),
                text = params.getString("text"),
                submit = params.optBoolean("submit", false),
                clear = params.optBoolean("clear", true),
            )
            "phone.wait_for" -> RobotAccessibilityService.waitFor(
                query = params.getString("text"),
                timeoutMs = params.optLong("timeout_ms", 6000L),
            )
            "phone.click_text" -> RobotAccessibilityService.clickText(
                query = params.getString("text"),
                exact = params.optBoolean("exact", false),
                index = params.optInt("index", 0),
            )
            "phone.tap" -> RobotAccessibilityService.tap(
                x = params.getDouble("x").toFloat(),
                y = params.getDouble("y").toFloat(),
                longPress = params.optBoolean("long_press", false),
            )
            "phone.type_text" -> RobotAccessibilityService.typeText(
                text = params.getString("text"),
                hint = params.optString("hint", ""),
                submit = params.optBoolean("submit", false),
            )
            "phone.swipe" -> RobotAccessibilityService.swipe(
                direction = if (params.has("direction")) params.optString("direction") else null,
                x1 = if (params.has("x1")) params.getDouble("x1").toFloat() else null,
                y1 = if (params.has("y1")) params.getDouble("y1").toFloat() else null,
                x2 = if (params.has("x2")) params.getDouble("x2").toFloat() else null,
                y2 = if (params.has("y2")) params.getDouble("y2").toFloat() else null,
                durationMs = params.optLong("duration_ms", 320L),
            )
            "phone.nav" -> RobotAccessibilityService.nav(app, params.getString("action"))
            "phone.notifications" -> RobotNotificationListener.listNotifications(
                limit = params.optInt("limit", 20),
                packageFilter = params.optString("package", ""),
            )
            "robot.face_status" -> FaceIdEngine.statusJson(app)
            "robot.vip_status" -> RobotNotificationListener.vipStatusJson(app)
            "robot.daily_briefing" -> {
                val kind = params.optString("kind", "").trim().lowercase()
                if (kind == "morning" || kind == "evening") {
                    check(!CallSession.isActive() && !RobotState.approvalPending && !DeskReading.current.active) {
                        "Điện thoại đang bận. Anh thử lại sau nhé."
                    }
                    val activeTasks = DeskBoardStore.listTasks(app, "open").filter(DeskPolicy::canShare)
                        .take(6)
                        .joinToString("\n") { "- [${it.status}] ${it.title}" }
                    Startup.ensurePython(app)
                    val raw = com.chaquo.python.Python.getInstance().getModule("androidtv.proactive")
                        .callAttr("daily_briefing", kind, activeTasks, shouldAutoOpenCall())
                        .toString()
                    JSONObject(raw)
                } else {
                    JSONObject()
                        .put("enabled", RobotState.dailyBriefingEnabled(app))
                        .put("morning_done_today", RobotState.hasRunDailyBriefingToday(app, "morning"))
                        .put("evening_done_today", RobotState.hasRunDailyBriefingToday(app, "evening"))
                }
            }
            "robot.who_is_there" -> {
                check(FaceIdEngine.modelAvailable(app)) { "Import the face model in EddyDesk first" }
                require(app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { "No camera on this device" }
                val bmp = SilentCameraCapture.captureSilentBitmap(app, useFront = true, timeoutMs = 5500L)
                    ?: error("Could not capture front camera frame")
                try {
                    val res = FaceIdEngine.identify(app, bmp)
                    val out = JSONObject()
                        .put("face_detected", res.faceDetected)
                        .put("role", res.role)
                        .put("name", res.name)
                        .put("similarity", String.format(java.util.Locale.US, "%.3f", res.similarity).toDouble())
                        .put("owner_similarity", String.format(java.util.Locale.US, "%.3f", res.bestOwnerSim).toDouble())
                        .put("quality_note", res.qualityNote)
                        .put("face_count", res.faceCount)
                        .put("owner_enrolled", FaceIdEngine.hasOwnerEnrolled(app))
                    if (params.optBoolean("save_photo", false) || params.optBoolean("send_photo", false)) {
                        val jpeg = SilentCameraCapture.bitmapToJpeg(bmp, quality = 84, maxEdge = 1080)
                        val rel = "screenshots/who_is_there.jpg"
                        val file = workspaceFile(app, rel)
                        file.parentFile?.mkdirs()
                        file.writeBytes(jpeg)
                        out.put("workspace_path", rel).put("bytes", jpeg.size)
                    }
                    out
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            "desk.work_status" -> MuseWork.status()
            "desk.link_playback" -> onMain { MuseWork.voiceLink(params, CallSession.isActive()) }
            "desk.work_request" -> onMain {
                MuseWork.request(GadgetApplication.visibleActivity.get(), params.getString("id"), params.getString("action"))
            }
            "desk.task_upsert" -> {
                val t = DeskBoardStore.upsertTask(
                    context = app,
                    title = params.getString("title"),
                    detail = params.optString("detail", ""),
                    status = params.optString("status", "todo"),
                    source = params.optString("source", "eddy"),
                    id = if (params.has("id")) params.optString("id") else null,
                ) ?: error("Chưa lưu được việc. Kiểm tra bảng công việc và dung lượng điện thoại.")
                JSONObject().put("id", t.id).put("title", t.title).put("status", t.status)
            }
            "desk.task_list" -> DeskBoardStore.tasksToJson(app, params.optString("status", ""))
            "desk.automation_upsert" -> {
                val a = DeskBoardStore.upsertAutomation(
                    context = app,
                    name = params.getString("name"),
                    schedule = params.optString("schedule", ""),
                    description = params.optString("description", ""),
                    enabled = params.optBoolean("enabled", true),
                    lastResult = params.optString("last_result", ""),
                    id = if (params.has("id")) params.optString("id") else null,
                )
                JSONObject().put("id", a.id).put("name", a.name).put("enabled", a.enabled)
            }
            "desk.automation_list" -> DeskBoardStore.automationsToJson(app)
            else -> onMain { dispatch(command, params) }
        }
        JSONObject().put("ok", true).put("payload", payload).toString()
    } catch (exc: Exception) {
        val cause = exc.cause ?: exc
        val detail = if (cause is IllegalArgumentException || cause is IllegalStateException) cause.message else cause.javaClass.simpleName
        JSONObject().put("ok", false).put("error", detail ?: "native command failed").toString()
    }

    private fun dispatch(command: String, params: JSONObject): JSONObject = when (command) {
        "device.capabilities" -> {
            val pm = app.packageManager
            JSONObject().put("platform", "android").put("sdk", Build.VERSION.SDK_INT)
                .put("model", Build.MODEL).put("screen", true).put("can_present", canPresent())
                .put("native_media", true).put("speech", media.speechStatus())
                .put("microphone", Hardware.micAvailable(app))
                .put("microphone_permission", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                .put("speech_recognizer", Hardware.recognizerAvailable(app))
                .put("on_device_speech", Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(app))
                .put("camera", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                .put("camera_permission", app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                .put("offline_ocr", true).put("offline_barcodes", true).put("sensors", sensors.available())
                .put("phone_accessibility", RobotAccessibilityService.isConnected())
                .put("notification_listener", RobotNotificationListener.isConnected())
        }
        "apps.list" -> {
            val entries = linkedMapOf<String, JSONObject>()
            for (category in listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)) {
                @Suppress("DEPRECATION")
                val results = app.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
                for (result in results) entries[result.activityInfo.packageName] = JSONObject()
                    .put("package", result.activityInfo.packageName).put("name", result.loadLabel(app.packageManager).toString())
            }
            JSONObject().put("apps", JSONArray(entries.values.sortedBy { it.optString("name") }))
        }
        "screen.show" -> {
            val request = JSONObject(params.toString()).put("job_id", UUID.randomUUID().toString()).put("mode", "card")
            require(request.optString("text").length <= 20000 && request.optString("title").length <= 300) { "card text is too long" }
            val buttons = request.optJSONArray("buttons") ?: JSONArray()
            require(buttons.length() <= 6) { "maximum 6 buttons" }
            val ids = mutableSetOf<String>()
            for (i in 0 until buttons.length()) {
                val button = buttons.getJSONObject(i)
                require(button.getString("id").matches(Regex("[A-Za-z0-9_-]{1,64}")) && ids.add(button.getString("id"))) { "button IDs must be unique" }
                require(button.getString("label").length in 1..100) { "invalid button label" }
            }
            if (request.has("ttl_s")) require(request.getInt("ttl_s") in 1..86400) { "ttl_s must be 1..86400" }
            if (request.has("image")) resourceUri(app, request.getString("image"))
            if (!CallActivity.offerCard(request)) open(DisplayActivity::class.java, request)
            JSONObject().put("state", "requested").put("job_id", request.getString("job_id"))
        }
        "screen.clear" -> { museScreen.get()?.closeMuseScreen(); screen = JSONObject().put("state", "hidden"); screen }
        "screen.status" -> JSONObject(screen.toString())
        "media.play" -> {
            require(canPresent()) { "Open the app or grant overlay access to show the player" }
            val result = media.play(params)
            open(DisplayActivity::class.java, JSONObject().put("mode", "media").put("job_id", result.getString("job_id")))
            result
        }
        "media.control" -> media.control(params)
        "media.status" -> media.status()
        "speech.say" -> media.speak(params)
        "speech.status" -> media.speechStatus()
        "speech.stop" -> media.stopSpeech()
        "voice.listen" -> {
            require(Hardware.micAvailable(app)) { "No microphone on this device" }
            require(Hardware.recognizerAvailable(app)) { "No speech recognizer on this device. Install or enable one, for example the Google app." }
            open(VoiceActivity::class.java)
            JSONObject().put("state", "awaiting_user")
        }
        "camera.capture" -> {
            require(app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { "No camera on this device" }
            open(CameraActivity::class.java)
            JSONObject().put("state", "awaiting_user")
        }
        "robot.face" -> {
            val mood = RobotState.Mood.parse(params.getString("mood"))
            val subtitle = params.optString("subtitle", "")
            val ttlMs = if (params.has("ttl_s")) (params.getInt("ttl_s").coerceIn(3, 300) * 1000L) else 25_000L
            val speak = params.optBoolean("speak", false)
            if (params.optBoolean("approval", false) || params.getString("mood").trim().lowercase() in
                setOf("approval", "needs_approval", "duyet")) {
                JSONObject().put("state", "ignored").put("approval", false)
            } else {
                RobotState.setFace(mood, subtitle, ttlMs = if (mood == RobotState.Mood.IDLE || mood == RobotState.Mood.SLEEP) 0L else ttlMs)
                RobotState.wakeScreen(app, 10_000L)
                if (canPresent()) open(RobotFaceActivity::class.java)
                if (speak && subtitle.isNotBlank()) RobotState.speakVietnamese(app, subtitle, force = false)
                JSONObject().put("state", "shown").put("mood", mood.name.lowercase()).put("approval", false)
            }
        }
        "robot.open_muse" -> {
            val reason = params.optString("reason", "Mở Muse")
            val speak = params.optBoolean("speak", false)
            RobotState.wakeScreen(app, 12_000L)
            RobotState.setFace(RobotState.Mood.IDLE, reason, ttlMs = 60_000L)
            if (speak && reason.isNotBlank()) {
                RobotState.speakVietnamese(app, "Anh ơi, $reason", force = false)
            }
            val launched = RobotState.openOfficialMuse(app)
            JSONObject().put("launched", launched).put("package", RobotState.OFFICIAL_MUSE_PACKAGE)
        }
        "robot.snap" -> {
            require(app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { "No camera on this device" }
            val lens = params.optString("lens", "front").lowercase()
            require(lens in listOf("front", "back")) { "lens must be front or back" }
            RobotState.wakeScreen(app, 15_000L)
            open(QuickSnapActivity::class.java, JSONObject().put("prompt", params.optString("prompt", "")).put("lens", lens))
            JSONObject().put("state", "capturing").put("lens", lens)
        }
        "robot.watch" -> {
            require(app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { "No camera on this device" }
            val lens = params.optString("lens", "front").lowercase()
            require(lens in listOf("front", "back")) { "lens must be front or back" }
            val frames = params.optInt("frames", 4).coerceIn(2, 6)
            val durationS = params.optDouble("duration_s", 4.5).coerceIn(2.0, 10.0)
            RobotState.wakeScreen(app, 25_000L)
            open(
                VisionCaptureActivity::class.java,
                JSONObject()
                    .put("mode", "watch")
                    .put("lens", lens)
                    .put("frames", frames)
                    .put("duration_s", durationS)
                    .put("prompt", params.optString("prompt", ""))
                    .put("speak", params.optBoolean("speak", true))
                    .put("open_call", params.optBoolean("open_call", false) && shouldAutoOpenCall())
                    .put("auto_start", true),
            )
            JSONObject().put("state", "watching").put("lens", lens).put("frames", frames).put("duration_s", durationS)
        }
        "robot.record_video" -> {
            require(app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { "No camera on this device" }
            val lens = params.optString("lens", "front").lowercase()
            require(lens in listOf("front", "back")) { "lens must be front or back" }
            val durationS = params.optDouble("duration_s", 6.0).coerceIn(3.0, 12.0)
            RobotState.wakeScreen(app, 30_000L)
            open(
                VisionCaptureActivity::class.java,
                JSONObject()
                    .put("mode", "video")
                    .put("lens", lens)
                    .put("duration_s", durationS)
                    .put("with_audio", params.optBoolean("with_audio", true))
                    .put("prompt", params.optString("prompt", ""))
                    .put("speak", params.optBoolean("speak", true))
                    .put("open_call", params.optBoolean("open_call", false) && shouldAutoOpenCall())
                    .put("auto_start", true),
            )
            JSONObject().put("state", "recording").put("lens", lens).put("duration_s", durationS)
        }
        "robot.announce" -> {
            val text = params.getString("text").trim()
            val mood = RobotState.Mood.parse(params.optString("mood", "speaking"))
            val openCall = params.optBoolean("open_call", false) && shouldAutoOpenCall()
            if (MuseWork.mode == 0) RobotState.wakeScreen(app, 18_000L)
            if (MuseWork.mode == 0) RobotState.setFace(mood, text.take(260), ttlMs = 30_000L)
            DeskBoardStore.upsertTask(
                context = app,
                title = text.take(88),
                detail = text.take(400),
                status = "done",
                source = "announce",
            )
            if (MuseWork.mode == 0 && canPresent()) open(RobotFaceActivity::class.java)
            if (openCall && !CallSession.isActive() && CallSession.permissionCheck(app)) {
                CallSession.start(app, video = false, proactiveGreeting = true)
            }
            JSONObject().put("state", "announced").put("open_call", openCall)
        }
        "robot.pomodoro" -> {
            val action = params.getString("action").trim().lowercase()
            val label = params.optString("label", "")
            when (action) {
                "start", "focus" -> {
                    val mins = params.optInt("minutes", 25)
                    val res = PomodoroTimer.startFocus(app, mins, label)
                    RobotState.wakeScreen(app, 12_000L)
                    if (canPresent()) open(RobotFaceActivity::class.java)
                    res
                }
                "break" -> {
                    val mins = params.optInt("minutes", 5)
                    val res = PomodoroTimer.startBreak(app, mins)
                    RobotState.wakeScreen(app, 12_000L)
                    if (canPresent()) open(RobotFaceActivity::class.java)
                    res
                }
                "pause" -> PomodoroTimer.pause()
                "resume" -> {
                    val res = PomodoroTimer.resume()
                    RobotState.wakeScreen(app, 10_000L)
                    if (canPresent()) open(RobotFaceActivity::class.java)
                    res
                }
                "add" -> PomodoroTimer.addMinutes(params.optInt("minutes", 5))
                "stop" -> PomodoroTimer.stop()
                "status" -> PomodoroTimer.statusJson()
                else -> throw IllegalArgumentException("action must be start, break, pause, resume, add, stop, or status")
            }
        }
        "intent.send" -> sendIntent(params)
        else -> error("unsupported native command")
    }

    /** Developer mode only, and only on behalf of an Android custom command. Never logs data or extras. */
    private fun sendIntent(params: JSONObject): JSONObject {
        check(AppSettings.read(app).optBoolean("developer", false)) { "intent.send needs trusted developer mode" }
        val action = params.getString("action")
        require(action.isNotBlank() && action.length <= 256) { "invalid intent action" }
        val target = if (params.has("target")) params.getString("target") else "activity"
        require(target == "activity" || target == "broadcast" || target == "service") { "intent target must be activity, broadcast or service" }
        val intent = Intent(action)
        if (target == "activity") intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (params.has("component")) intent.component = componentOf(params.get("component"))
        require(target != "service" || intent.component != null) { "intent service needs a component" }
        if (params.has("data")) {
            val data = params.getString("data")
            require(data.isNotEmpty() && data.length <= 4096) { "invalid intent data" }
            intent.data = Uri.parse(data)
        }
        if (params.has("package")) intent.setPackage(params.getString("package").also {
            require(it.length in 1..256) { "invalid package" }
            require(it != app.packageName) { "intent can't target this app" }
        })
        params.optJSONObject("extras")?.let { extras ->
            require(extras.length() <= 50) { "at most 50 extras" }
            for (key in extras.keys()) {
                val value = extras.get(key)
                require(key.length in 1..128 && value is String && value.length <= 8192) { "extras must be text" }
                intent.putExtra(key, value)
            }
        }
        when (target) {
            "broadcast" -> try {
                app.sendBroadcast(intent)
            } catch (_: SecurityException) {
                error("not allowed")
            }
            "service" -> {
                val started = try {
                    app.startService(intent)
                } catch (_: IllegalStateException) {
                    error("this service can't be started from the background")
                } catch (_: SecurityException) {
                    error("not allowed")
                }
                if (started == null) error("no app can handle this intent")
            }
            else -> try {
                app.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                error("no app can handle this intent")
            } catch (_: SecurityException) {
                error("no app can handle this intent")
            }
        }
        return JSONObject().put("state", "dispatched").put("target", target)
    }

    /** "<package>/<class>"; a class starting with "." is under the package, as in `am`. Rejects anything else with a fixed error. */
    private fun componentOf(value: Any): ComponentName {
        val text = value as? String
        val match = text?.let { COMPONENT.matchEntire(it) }
        require(match != null && match.groupValues[2].trimStart('.').isNotEmpty()) { "intent component must be <package>/<class>" }
        val (pkg, cls) = match.destructured.let { it.component1() to it.component2() }
        // This app's own private components must not be reachable from a custom command.
        require(pkg != app.packageName) { "intent can't target this app" }
        return ComponentName(pkg, if (cls.startsWith(".")) pkg + cls else cls)
    }

    private fun vision(params: JSONObject): JSONObject {
        val path = workspaceFile(app, params.getString("path"))
        require(path.isFile && path.length() <= 16 * 1024 * 1024) { "image missing or exceeds 16 MiB" }
        val mode = params.optString("mode", "both")
        require(mode in listOf("text", "barcode", "both")) { "mode must be text, barcode or both" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path.path, bounds)
        require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000) { "unsupported image dimensions" }
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth / options.inSampleSize > 2048 || bounds.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeFile(path.path, options) ?: error("cannot decode image")
        try {
            val rotation = try {
                when (androidx.exifinterface.media.ExifInterface(path.path).getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } catch (_: Exception) { 0 }
            val image = InputImage.fromBitmap(bitmap, rotation)
            val result = JSONObject().put("processing", "on_device").put("path", params.getString("path"))
            if (mode != "barcode") {
                val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                try { result.put("text", Tasks.await(recognizer.process(image), 20, TimeUnit.SECONDS).text.take(20000)) }
                finally { recognizer.close() }
            }
            if (mode != "text") {
                val scanner = BarcodeScanning.getClient()
                try {
                    val codes = Tasks.await(scanner.process(image), 15, TimeUnit.SECONDS)
                    result.put("barcodes", JSONArray(codes.take(50).map { JSONObject().put("value", it.rawValue?.take(4096)).put("format", it.format) }))
                } finally { scanner.close() }
            }
            return result
        } finally { bitmap.recycle() }
    }

    fun close() {
        closed = true
        museScreen.get()?.closeMuseScreen()
        media.close()
        sensors.close()
        if (current === this) {
            current = null
            main.post { if (current == null) MuseWork.disconnect() }
        }
    }
}
