// Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import ai.muse.gadgeteverywhere.Ui.dp

/**
 * Pixel 4 Desk Robot Control Hub — 5 practical tabs:
 *   0: Robot      (Big OLED face launcher, quick call/test real Eddy voice, live toggles)
 *   1: Công việc  (Live approval banner, follow-up tasks from Eddy + quick add/delegate)
 *   2: Automation (Eddy schedules/cron notes + local Pixel 4 automation rules)
 *   3: Chat       (Direct chat, photos, voice notes with Eddy)
 *   4: Cài đặt    (Settings, Diagnostics, Pair, capability checks)
 */
class ControlActivity : Activity() {
    companion object {
        private const val REQUEST_FACE_MODEL = 72
        const val TAB_ROBOT = 0
        const val TAB_TASKS = 1
        private const val TAB_AUTO = 2
        private const val TAB_CHAT = 3
        private const val TAB_SETTINGS = 4
    }

    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var connection: TextView
    private val navigation = mutableListOf<Button>()
    private var page = TAB_ROBOT
    private var profile = DeskProfile()

    // Drafts across tab switches / recreations
    private var taskFilter = "open"
    private var taskDraft = ""
    private var addingTask = false
    private val compactLandscape get() = resources.configuration.run {
        screenWidthDp >= 660 && screenWidthDp > screenHeightDp && screenHeightDp < 520
    }
    private var autoNameDraft = ""
    private var autoScheduleDraft = ""
    private var autoDescDraft = ""

    private var taskInput: EditText? = null
    private var autoNameInput: EditText? = null
    private var autoScheduleInput: EditText? = null
    private var autoDescInput: EditText? = null

    private var wakeButton: Button? = null
    private var homeState: TextView? = null
    private var homeMeta: TextView? = null
    private var pairingDialog: AlertDialog? = null
    private var serviceButton: Button? = null
    private var voiceToggleBtn: Button? = null
    private var autoCallToggleBtn: Button? = null
    private var micFilterBtn: Button? = null
    private var testVoiceBtn: Button? = null
    private var pomoQuickBtn: Button? = null
    private var faceSummaryView: TextView? = null
    private var strangerToggleBtn: Button? = null
    private var vipToggleBtn: Button? = null
    private var dailyBriefToggleBtn: Button? = null
    private var taskListContainer: LinearLayout? = null
    private var approvalContainer: LinearLayout? = null
    private var autoListContainer: LinearLayout? = null
    private var localAutoContainer: LinearLayout? = null

    private var resultView: TextView? = null
    private var details: TextView? = null
    private var lastResult: JSONObject? = null
    private var busy = false
    private val chat by lazy { ChatPage(this) }
    private val commandButtons = mutableListOf<Button>()
    private val handler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm dd/MM", Locale.getDefault())

    private val boardObserver: () -> Unit = {
        if (page == TAB_TASKS) renderTaskList()
        if (page == TAB_AUTO) renderAutomationList()
    }
    private val stateObserver: () -> Unit = {
        if (page == TAB_ROBOT) updateRobotToggles()
        if (page == TAB_TASKS) renderApprovalCard()
    }
    private val refresh = object : Runnable {
        override fun run() {
            updateConnection()
            handler.postDelayed(this, 1500)
        }
    }

    @android.annotation.SuppressLint("UseCompatLoadingForDrawables")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        profile = DeskProfile.read(this)
        WakeWord.openedFromNotice(this, intent)
        page = (state?.getInt("page") ?: intent.getIntExtra("page", TAB_ROBOT)).coerceIn(0, 4)
        taskFilter = state?.getString("taskFilter") ?: intent.getStringExtra("taskFilter") ?: "open"
        taskDraft = state?.getString("taskDraft") ?: ""
        autoNameDraft = state?.getString("autoNameDraft") ?: ""
        autoScheduleDraft = state?.getString("autoScheduleDraft") ?: ""
        autoDescDraft = state?.getString("autoDescDraft") ?: ""

        addingTask = state?.getBoolean("addingTask") ?: false
        val compact = compactLandscape
        val wide = compact || resources.configuration.screenWidthDp >= 840
        val root = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
            val insetX = dp(if (compact) 12 else if (wide) 28 else 16)
            val insetY = dp(if (compact) 6 else if (wide) 18 else 8)
            setPadding(insetX, insetY, insetX, insetY)
        }
        val sidebar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val brand = Ui.twoToneTitle(this, "Eddy", "Desk", if (wide && !compact) 24f else 20f)
        connection = Ui.bodyText(this, 13f).apply {
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(3), 0, dp(if (compact) 5 else 12))
        }
        sidebar.addView(brand)
        sidebar.addView(connection)

        val nav = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            if (!wide) setPadding(0, dp(6), 0, 0)
        }
        val tabs = listOf(
            "Robot" to R.drawable.ic_home,
            "Công việc" to R.drawable.ic_display,
            "Tự động" to R.drawable.ic_scenes,
            "Chat" to R.drawable.ic_chat,
            "Cài đặt" to R.drawable.ic_device,
        )
        tabs.forEachIndexed { index, (label, iconRes) ->
            val button = Ui.secondaryButton(this, label).apply {
                tag = "nav_$index"
                textSize = if (compact) 14f else if (wide) 15f else 11f
                minHeight = dp(if (wide) 48 else 58)
                setPadding(dp(if (wide) 14 else 2), dp(6), dp(if (wide) 12 else 2), dp(6))
                gravity = if (wide) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
                setBackgroundResource(R.drawable.nav_states)
                val icon = getDrawable(iconRes)!!.mutate().apply { setBounds(0, 0, dp(20), dp(20)) }
                if (wide) setCompoundDrawablesRelative(icon, null, null, null)
                else setCompoundDrawablesRelative(null, icon, null, null)
                compoundDrawablePadding = dp(if (wide) 10 else 4)
                layoutParams = LinearLayout.LayoutParams(if (wide) -1 else 0, -2, if (wide) 0f else 1f).apply {
                    if (wide) topMargin = dp(if (compact) 2 else 6)
                }
                setOnClickListener { selectPage(index) }
            }
            navigation.add(button)
            nav.addView(button)
        }

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        scroll = ScrollView(this).apply { isFillViewport = true; addView(content) }
        if (wide) {
            sidebar.addView(nav)
            if (!compact) sidebar.addView(Ui.bodyText(this, 12f).apply {
                text = getString(R.string.probe_version, Ui.appVersion(this@ControlActivity))
                setTextColor(getColor(R.color.ink_dim))
                setPadding(0, dp(16), 0, 0)
            })
            root.addView(ScrollView(this).apply { addView(sidebar) }, LinearLayout.LayoutParams(dp(if (compact) 141 else 172), -1).apply { marginEnd = dp(if (compact) 14 else 24) })
            root.addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
        } else {
            root.addView(sidebar)
            root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            root.addView(nav)
        }
        val insetFrame = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(getColor(R.color.bg))
            addView(root, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(insetFrame)
        selectPage(page)
    }

    private fun rememberFields() {
        taskInput?.let { taskDraft = it.text.toString() }
        autoNameInput?.let { autoNameDraft = it.text.toString() }
        autoScheduleInput?.let { autoScheduleDraft = it.text.toString() }
        autoDescInput?.let { autoDescDraft = it.text.toString() }
    }

    @android.annotation.SuppressLint("UseCompatTextViewDrawableApis")
    private fun selectPage(index: Int) {
        rememberFields()
        page = index.coerceIn(0, 4)
        chat.detach()
        taskInput = null; autoNameInput = null; autoScheduleInput = null; autoDescInput = null
        wakeButton = null; homeState = null; homeMeta = null; serviceButton = null
        voiceToggleBtn = null; autoCallToggleBtn = null; micFilterBtn = null; testVoiceBtn = null; pomoQuickBtn = null
        faceSummaryView = null; strangerToggleBtn = null; vipToggleBtn = null; dailyBriefToggleBtn = null
        taskListContainer = null; approvalContainer = null
        autoListContainer = null; localAutoContainer = null
        resultView = null; details = null
        commandButtons.clear()
        content.removeAllViews()

        navigation.forEachIndexed { i, button ->
            button.isSelected = i == page
            val color = getColor(if (i == page) R.color.accent else R.color.ink_dim)
            button.setTextColor(color)
            button.compoundDrawableTintList = ColorStateList.valueOf(color)
        }

        when (page) {
            TAB_ROBOT -> buildRobotTab()
            TAB_TASKS -> buildTasksTab()
            TAB_AUTO -> buildAutomationTab()
            TAB_CHAT -> chat.build(content)
            TAB_SETTINGS -> buildSettingsTab()
        }
        updateConnection()
        scroll.post { scroll.scrollTo(0, 0) }
    }

    // -------------------------------------------------------------------------
    // TAB 0: ROBOT
    // -------------------------------------------------------------------------
    private fun buildRobotTab() {
        if (!java.io.File(filesDir, "musegadget/pairing.json").isFile) {
            val welcome = Ui.card(this)
            welcome.addView(Ui.twoToneTitle(this, "Kết nối", "Muse", 24f))
            welcome.addView(Ui.bodyText(this, 15f).apply { setText(R.string.pair_first_help) })
            welcome.addView(action(R.string.home_pair, true, false) { startActivity(Intent(this, PairActivity::class.java)) })
            content.addView(welcome, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }
        val robotBtn = Button(this).apply {
            text = "Mở mặt ${profile.robot}"
            isAllCaps = false
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFF041422.toInt())
            background = pillBg(0xFF38BDF8.toInt(), 0xFFBAE6FD.toInt(), 18, strokeDp = 2)
            minHeight = dp(64)
            setPadding(dp(24), dp(14), dp(24), dp(14))
            setOnClickListener { RobotState.openRobotFace(this@ControlActivity) }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, dp(64)).apply { bottomMargin = dp(12) }
        }
        topRow.addView(robotBtn, LinearLayout.LayoutParams(0, -1, 1.25f).apply { marginEnd = dp(8) })
        wakeButton = chipBtn("Hey Eddy", 0xFF162A40.toInt(), 0xFFBAE6FD.toInt(), bold = true) {
            startActivity(Intent(this, SettingsActivity::class.java).putExtra("showWake", true))
        }
        topRow.addView(wakeButton, LinearLayout.LayoutParams(0, -1, 1f))
        content.addView(topRow)

        // Quick Desk Actions Row
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        }
        quickRow.addView(
            chipBtn("Gọi ${profile.robot} ngay", 0xFF22C55E.toInt(), 0xFF052E16.toInt(), bold = true) {
                if (DeviceBridge.current?.connection?.optString("state") != "connected") {
                    Toast.makeText(this, "Hãy kết nối Muse trước khi gọi.", Toast.LENGTH_LONG).show()
                } else if (!CallSession.permissionCheck(applicationContext)) {
                    startActivity(Intent(this, CallActivity::class.java).putExtra(CallActivity.EXTRA_AUTO_DIAL, true))
                } else {
                    startActivity(Intent(this, RobotFaceActivity::class.java))
                    if (!CallSession.isActive()) CallSession.start(applicationContext, false, false)
                }
            },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) },
        )
        pomoQuickBtn = chipBtn("Pomodoro ${profile.focusMinutes}p", 0xFFFB7185.toInt(), 0xFF1F050B.toInt(), bold = true) {
            if (!PomodoroTimer.isActive()) {
                PomodoroTimer.startFocus(this, profile.focusMinutes, "Tập trung sâu")
            }
            startActivity(Intent(this, RobotFaceActivity::class.java))
        }
        quickRow.addView(
            pomoQuickBtn,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) },
        )
        testVoiceBtn = chipBtn("Thử giọng ${profile.robot}", 0xFF1E3A5F.toInt(), 0xFF7DD3FC.toInt(), bold = true) {
            triggerTestEddyVoice()
        }
        quickRow.addView(
            testVoiceBtn,
            LinearLayout.LayoutParams(0, dp(48), 1.05f).apply { marginEnd = dp(8) },
        )
        quickRow.addView(
            chipBtn("Mở app Muse", 0xFFFBBF24.toInt(), 0xFF1A1200.toInt(), bold = true) {
                if (!RobotNotificationListener.openMuseApprovalCard(this)) {
                    Toast.makeText(this, "Không tìm thấy app Muse from Meta", Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(0, dp(48), 0.9f),
        )
        content.addView(quickRow)

        // Status & Live Desk Controls Card
        val statusPanel = Ui.card(this)
        homeState = Ui.bodyText(this, 20f).also { statusPanel.addView(it) }
        homeMeta = Ui.bodyText(this, 13f).apply {
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(4), 0, dp(10))
        }.also { statusPanel.addView(it) }

        val togglesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        }
        voiceToggleBtn = chipBtn("", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) {
            val next = !RobotState.eddyProactiveVoiceEnabled(this)
            RobotState.setEddyProactiveVoiceEnabled(this, next)
            updateRobotToggles()
            Toast.makeText(
                this,
                if (next) "${profile.robot} sẽ đọc lời nhắc" else "Chỉ hiện lời nhắc trên màn hình",
                Toast.LENGTH_SHORT,
            ).show()
        }
        autoCallToggleBtn = chipBtn("", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) {
            confirmToggle("Tự mở mic",
                "Khi máy mở khóa, robot có thể gọi Muse và gửi âm thanh sau lời nhắc, khi bạn vẫy tay hoặc khi máy tính yêu cầu qua LAN. Cần quyền mic. Hãy bật Giọng nhắc nếu muốn robot chủ động hỏi chuyện.",
                RobotState.proactiveAutoCallEnabled(this)) { RobotState.setProactiveAutoCallEnabled(this, it) }
        }
        micFilterBtn = chipBtn("", 0xFF1F2937.toInt(), 0xFFFDE68A.toInt()) {
            val order = listOf("balanced", "native", "strict", "no_barge")
            val next = order[(order.indexOf(RobotState.micFilterMode(this)) + 1) % order.size]
            RobotState.setMicFilterMode(this, next)
            updateRobotToggles()
        }
        togglesRow.addView(voiceToggleBtn, LinearLayout.LayoutParams(0, dp(46), 1.15f).apply { marginEnd = dp(6) })
        togglesRow.addView(autoCallToggleBtn, LinearLayout.LayoutParams(0, dp(46), 1.15f).apply { marginEnd = dp(6) })
        togglesRow.addView(micFilterBtn, LinearLayout.LayoutParams(0, dp(46), 0.9f))
        statusPanel.addView(togglesRow)

        serviceButton = action(R.string.probe_start_service, true, false) {
            if (GadgetService.lastState in listOf("stopped", "error")) {
                if (!java.io.File(filesDir, "musegadget/pairing.json").isFile) {
                    startActivity(Intent(this, PairActivity::class.java))
                    return@action
                }
                val missing = Startup.missingPermissions(this, Startup.NOTIFICATION_PERMISSIONS)
                if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 2)
                GadgetService.start(this)
            } else GadgetService.stop(this)
            updateConnection()
        }
        statusPanel.addView(
            Ui.actions(
                this,
                serviceButton!!,
                action(R.string.home_pair, command = false) { startActivity(Intent(this, PairActivity::class.java)) },
            ),
        )
        statusPanel.addView(
            Ui.actions(this,
                Ui.secondaryButton(this, "Cá nhân hóa").apply { setOnClickListener { editProfile() } },
                Ui.secondaryButton(this, "Kết nối máy tính").apply { setOnClickListener { showPcConnection() } },
            ),
        )
        content.addView(statusPanel)

        // Vision & Offline Face Recognition Card
        val visionPanel = Ui.card(this)
        visionPanel.addView(TextView(this).apply {
            text = "Camera và nhận diện khuôn mặt"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFF38BDF8.toInt())
        })
        faceSummaryView = Ui.bodyText(this, 13f).apply {
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(4), 0, dp(10))
        }.also { visionPanel.addView(it) }
        val visionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        visionRow.addView(
            chipBtn(if (FaceIdEngine.modelAvailable(this)) "Lưu / Thử khuôn mặt" else "Nạp mô hình khuôn mặt",
                0xFF0C2A44.toInt(), 0xFF7DD3FC.toInt(), bold = true) {
                if (FaceIdEngine.modelAvailable(this)) startActivity(Intent(this, FaceEnrollActivity::class.java))
                else chooseFaceModel()
            },
            LinearLayout.LayoutParams(0, dp(44), 1.15f).apply { marginEnd = dp(6) },
        )
        visionRow.addView(
            chipBtn("Quay xem / Video", 0xFF0B2922.toInt(), 0xFF2DD4BF.toInt(), bold = true) {
                startActivity(
                    Intent(this, VisionCaptureActivity::class.java).putExtra(
                        "request",
                        JSONObject().put("mode", "watch").put("auto_start", false).toString(),
                    ),
                )
            },
            LinearLayout.LayoutParams(0, dp(44), 1.05f).apply { marginEnd = dp(6) },
        )
        strangerToggleBtn = chipBtn("", 0xFF1E293B.toInt(), 0xFFFDE68A.toInt()) {
            toggleStrangerAlert(this) { updateRobotToggles() }
        }
        visionRow.addView(strangerToggleBtn, LinearLayout.LayoutParams(0, dp(44), 1f))
        visionPanel.addView(visionRow)

        val execRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        vipToggleBtn = chipBtn("", 0xFF1E293B.toInt(), 0xFF4ADE80.toInt()) {
            confirmToggle("Theo dõi tin VIP",
                "Cần cấp quyền Đọc thông báo. Tên người gửi và nội dung tin nhắn từ các ứng dụng hỗ trợ có thể được gửi đến Muse để phân loại.",
                RobotState.vipWatcherEnabled(this)) { RobotState.setVipWatcherEnabled(this, it) }
        }
        dailyBriefToggleBtn = chipBtn("", 0xFF1E293B.toInt(), 0xFF38BDF8.toInt()) {
            confirmToggle("Báo cáo tự động",
                "Khi mở mặt robot, camera trước có thể tự kiểm tra sự hiện diện tối đa 3 lần mỗi ngày nếu bạn đã cấp quyền. Danh sách công việc có thể được gửi đến Muse để tạo báo cáo. Bật Giọng nhắc để nghe báo cáo.",
                RobotState.dailyBriefingEnabled(this)) { RobotState.setDailyBriefingEnabled(this, it) }
        }
        execRow.addView(vipToggleBtn, LinearLayout.LayoutParams(0, dp(44), 1.05f).apply { marginEnd = dp(6) })
        execRow.addView(dailyBriefToggleBtn, LinearLayout.LayoutParams(0, dp(44), 1.05f).apply { marginEnd = dp(6) })
        execRow.addView(
            chipBtn("Nghe báo cáo", 0xFF1E3A5F.toInt(), 0xFFBAE6FD.toInt(), bold = true) {
                if (CallSession.isActive() || RobotState.approvalPending || DeskReading.current.active) {
                    Toast.makeText(this, "Điện thoại đang bận. Nghe báo cáo sau khi xong nhé.", Toast.LENGTH_SHORT).show()
                    return@chipBtn
                }
                val cal = java.util.Calendar.getInstance()
                val kind = if (cal.get(java.util.Calendar.HOUR_OF_DAY) >= 17) "evening" else "morning"
                Toast.makeText(this, if (kind == "evening") "${profile.robot} đang chuẩn bị Chốt ngày…" else "${profile.robot} đang chuẩn bị Mở ngày…", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, RobotFaceActivity::class.java))
                LocalClient.execute(this, "robot.daily_briefing", JSONObject().put("kind", kind)) { result ->
                    val payload = result.optJSONObject("payload") ?: result
                    if (!payload.optBoolean("spoken") && !DeskReading.current.active && !CallSession.isActive()) {
                        RobotState.setFace(RobotState.Mood.IDLE, payload.optString("summary")
                            .ifBlank { "Chưa đọc được báo cáo. Anh kiểm tra kết nối Muse nhé." }, 12_000L)
                    }
                }
            },
            LinearLayout.LayoutParams(0, dp(44), 0.95f),
        )
        visionPanel.addView(execRow)
        content.addView(visionPanel)

        updateRobotToggles()
    }

    private fun updateRobotToggles() {
        wakeButton?.apply {
            val status = when {
                WakeWord.isListening() -> "Đang nghe"
                !WakeWord.enabled(this@ControlActivity) -> "Đã tắt"
                WakeWord.stoppedByItself() -> "Cần bật lại"
                else -> "Tạm dừng"
            }
            val label = "Hey Eddy  ·  $status"
            if (text != label) text = label
        }
        val voiceOn = RobotState.eddyProactiveVoiceEnabled(this)
        voiceToggleBtn?.apply {
            text = if (voiceOn) "Giọng nhắc: BẬT" else "Giọng nhắc: TẮT"
            setTextColor(if (voiceOn) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
            background = pillBg(if (voiceOn) 0xFF0B291A.toInt() else 0xFF1E293B.toInt(), if (voiceOn) 0xFF22C55E.toInt() else 0xFF334155.toInt(), 12)
        }
        val autoCallOn = RobotState.proactiveAutoCallEnabled(this)
        autoCallToggleBtn?.apply {
            text = if (autoCallOn) "Tự mở mic: BẬT" else "Tự mở mic: TẮT"
            setTextColor(if (autoCallOn) 0xFF38BDF8.toInt() else 0xFF94A3B8.toInt())
            background = pillBg(if (autoCallOn) 0xFF0C2438.toInt() else 0xFF1E293B.toInt(), if (autoCallOn) 0xFF38BDF8.toInt() else 0xFF334155.toInt(), 12)
        }
        val mode = RobotState.micFilterMode(this)
        micFilterBtn?.text = RobotState.micFilterLabel(mode)
        pomoQuickBtn?.text = when (PomodoroTimer.phase) {
            PomodoroTimer.Phase.FOCUS -> "Pomo ${PomodoroTimer.formattedRemaining()}"
            PomodoroTimer.Phase.BREAK -> "Nghỉ ${PomodoroTimer.formattedRemaining()}"
            PomodoroTimer.Phase.PAUSED -> "Dừng ${PomodoroTimer.formattedRemaining()}"
            PomodoroTimer.Phase.IDLE -> "Pomodoro ${profile.focusMinutes}p"
        }

        RobotState.updateBattery(this)
        val bat = if (RobotState.batteryPct >= 0) "${RobotState.batteryPct}% (${String.format(Locale.US, "%.1f", RobotState.batteryTempC)}°C)" else "--"
        val a11y = if (RobotAccessibilityService.isConnected()) "BẬT" else "TẮT"
        val notif = if (RobotNotificationListener.isConnected()) "BẬT" else "TẮT"
        val pendingCount = if (RobotState.approvalPending) 1 else 0
        val autoCount = DeskBoardStore.listAutomations(this).count { it.enabled }
        val pomoNote = if (PomodoroTimer.isActive()) "  ·  Pomodoro: ${PomodoroTimer.formattedRemaining()}" else ""
        homeMeta?.text = "Pin: $bat  ·  Điều khiển app: $a11y  ·  Bắt duyệt Muse: $notif  ·  Chờ duyệt: $pendingCount  ·  Automation: $autoCount$pomoNote"

        val alertOn = FaceIdEngine.isStrangerAlertEnabled(this)
        val hasOwner = FaceIdEngine.hasOwnerEnrolled(this)
        val faceNote = if (hasOwner) {
            "${FaceIdEngine.summaryText(this)}  ·  Báo người lạ: ${if (alertOn) "BẬT" else "TẮT"}"
        } else {
            if (FaceIdEngine.modelAvailable(this)) "Chưa lưu khuôn mặt. Dữ liệu nhận diện được lưu trên máy."
            else "Nhận diện đang tắt. Mô hình là tùy chọn, không cần để dùng Muse."
        }
        faceSummaryView?.text = faceNote
        strangerToggleBtn?.apply {
            isEnabled = hasOwner && FaceIdEngine.modelAvailable(this@ControlActivity)
            text = if (alertOn) "Báo người lạ: BẬT" else "Báo người lạ: TẮT"
            setTextColor(if (alertOn) 0xFFFDE68A.toInt() else 0xFF94A3B8.toInt())
            background = pillBg(
                if (alertOn) 0xFF2B1C06.toInt() else 0xFF1E293B.toInt(),
                if (alertOn) 0xFFFBBF24.toInt() else 0xFF334155.toInt(),
                12,
            )
        }
        val vipOn = RobotState.vipWatcherEnabled(this)
        vipToggleBtn?.apply {
            text = if (vipOn) "Canh tin VIP: BẬT" else "Canh tin VIP: TẮT"
            setTextColor(if (vipOn) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
            background = pillBg(
                if (vipOn) 0xFF0B291A.toInt() else 0xFF1E293B.toInt(),
                if (vipOn) 0xFF22C55E.toInt() else 0xFF334155.toInt(),
                12,
            )
        }
        val dailyOn = RobotState.dailyBriefingEnabled(this)
        dailyBriefToggleBtn?.apply {
            text = if (dailyOn) "Mở/Chốt ngày: BẬT" else "Mở/Chốt ngày: TẮT"
            setTextColor(if (dailyOn) 0xFF38BDF8.toInt() else 0xFF94A3B8.toInt())
            background = pillBg(
                if (dailyOn) 0xFF0C2438.toInt() else 0xFF1E293B.toInt(),
                if (dailyOn) 0xFF38BDF8.toInt() else 0xFF334155.toInt(),
                12,
            )
        }
    }

    private fun confirmToggle(title: String, disclosure: String, enabled: Boolean, change: (Boolean) -> Unit) {
        if (enabled) {
            change(false)
            updateRobotToggles()
        } else {
            AlertDialog.Builder(this).setTitle(title).setMessage(disclosure)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Bật") { _, _ -> change(true); updateRobotToggles() }.show()
        }
    }

    private fun editProfile() {
        val form = Ui.card(this)
        fun field(label: String, value: String, numeric: Boolean = false): EditText {
            form.addView(Ui.bodyText(this, 14f).apply { text = label })
            return Ui.field(this, label).apply {
                if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(android.text.InputFilter.LengthFilter(if (numeric) 3 else 32))
                setText(value)
                form.addView(this)
            }
        }
        val robot = field("Tên hiển thị của robot", profile.robot)
        val owner = field("Cách robot gọi bạn", profile.owner)
        form.addView(Ui.bodyText(this, 13f).apply {
            text = "Tên dùng trên màn hình và trong lời nhắc gửi tới Muse. Câu đánh thức vẫn là “Hey Eddy”."
        })
        val focus = field("Tập trung (1–180 phút)", profile.focusMinutes.toString(), true)
        val pause = field("Nghỉ ngắn (1–60 phút)", profile.breakMinutes.toString(), true)
        val tasks = android.widget.CheckBox(this).apply {
            text = "Hiện công việc trên mặt robot"
            isChecked = profile.showTasks
            form.addView(this)
        }
        AlertDialog.Builder(this).setTitle("Cá nhân hóa")
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Lưu") { _, _ ->
                val next = DeskProfile.fromFields(robot.text.toString(), owner.text.toString(),
                    focus.text.toString(), pause.text.toString(), tasks.isChecked)
                try {
                    next.save(this)
                    profile = next
                    selectPage(TAB_ROBOT)
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.settings_save_failed, Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    private fun chooseFaceModel() {
        AlertDialog.Builder(this).setTitle("Nạp mô hình tùy chọn")
            .setMessage("Chỉ chọn tệp w600k_mbf.onnx mà bạn có quyền sử dụng. Ứng dụng kiểm tra SHA-256 và lưu bản sao riêng trên máy. Chỉ đăng ký khuôn mặt khi đã có sự đồng ý.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Chọn tệp") { _, _ ->
                val request = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                Startup.openSettings(this, request) { startActivityForResult(it, REQUEST_FACE_MODEL) }
            }.show()
    }

    private fun importFaceModel(uri: android.net.Uri) {
        if (uri.scheme != "content") return
        Thread({
            val success = runCatching {
                checkNotNull(contentResolver.openInputStream(uri)).use { FaceModel.install(filesDir, it) }
            }.isSuccess
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (page == TAB_ROBOT) selectPage(TAB_ROBOT)
                Toast.makeText(this, if (success) "Đã nạp mô hình. Chọn Lưu / Thử khuôn mặt để đăng ký."
                    else "Không đọc được tệp hoặc SHA-256 không khớp. Hãy kiểm tra w600k_mbf.onnx.", Toast.LENGTH_LONG).show()
            }
        }, "face-model-import").start()
    }

    private fun showPcConnection() {
        val enabled = DeskPushServer.enabled(this)
        val ip = DeviceBridge.current?.deviceIp()?.takeIf { it.ok }?.message
        val message = when {
            !enabled -> "Tùy chọn cho máy tính. Chỉ bật trên Wi-Fi riêng đáng tin cậy. Mã LAN và nội dung được gửi qua HTTP không mã hóa. Người có mã có thể gửi nội dung, đọc lịch sử và yêu cầu cuộc gọi."
            ip == null -> "Đã bật LAN. Bật dịch vụ và kết nối điện thoại với cùng Wi-Fi của máy tính rồi mở lại mục này."
            else -> "IP điện thoại   $ip\nCổng   ${DeskPushServer.PORT}\n\nTrong tiện ích Chrome, nhập IP điện thoại và Mã LAN, sau đó chọn Lưu và kiểm tra. Tắt LAN để thu hồi mã này."
        }
        val dialog = AlertDialog.Builder(this).setTitle("Kết nối máy tính").setMessage(message)
            .setNegativeButton("Đóng", null)
            .setPositiveButton(if (enabled) "Tắt LAN và thu hồi mã" else "Bật kết nối LAN") { _, _ ->
                try {
                    DeskPushServer.setEnabled(this, !enabled)
                    if (!enabled) showPcConnection()
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.settings_save_failed, Toast.LENGTH_LONG).show()
                }
            }
        if (enabled) dialog.setNeutralButton("Xem mã kết nối") { _, _ -> showPcCode() }
        dialog.show()
    }

    private fun showPcCode() {
        val lock = getSystemService(KeyguardManager::class.java)
        if (lock == null || lock.isKeyguardLocked || lock.isDeviceLocked) {
            Toast.makeText(this, "Mở khóa điện thoại trước khi xem mã.", Toast.LENGTH_LONG).show()
            return
        }
        val token = try { DeskPushServer.token(this) ?: return } catch (_: Exception) {
            Toast.makeText(this, "Chưa lấy được mã kết nối.", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = AlertDialog.Builder(this).setTitle("Mã LAN riêng của điện thoại")
            .setMessage("$token\n\nChỉ nhập vào ô Mã LAN trên máy tính của bạn. Không dùng SDK token. Mã sẽ ẩn sau 45 giây.")
            .setPositiveButton("Ẩn mã", null).create()
        val window = dialog.window ?: return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val hide = Runnable { dialog.dismiss() }
        dialog.setOnDismissListener {
            handler.removeCallbacks(hide)
            if (pairingDialog === dialog) pairingDialog = null
        }
        pairingDialog = dialog
        dialog.show()
        handler.postDelayed(hide, 45_000L)
    }

    private fun triggerTestEddyVoice() {
        if (CallSession.isActive() || DeskReading.current.active || RobotState.approvalPending) {
            Toast.makeText(this, "Chờ điện thoại rảnh rồi thử giọng nhé.", Toast.LENGTH_SHORT).show()
            return
        }
        testVoiceBtn?.isEnabled = false
        testVoiceBtn?.text = "Đang chuẩn bị…"
        Thread({
            val msg = "Chào ${profile.owner}, mình là ${profile.robot}. Đây là đoạn thử giọng."
            val result = try {
                Startup.ensurePython(applicationContext)
                val raw = Python.getInstance().getModule("androidtv.proactive")
                    .callAttr("announce_sync", msg, "happy", true)
                    .toString()
                JSONObject(raw)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
            }
            handler.post {
                testVoiceBtn?.isEnabled = true
                testVoiceBtn?.text = "Thử giọng ${profile.robot}"
                if (result.optBoolean("ok")) {
                    Toast.makeText(
                        this,
                        "Đã nhận âm thanh thử giọng.",
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "Chưa phát được giọng ${profile.robot}: ${result.optString("mode", result.optString("error"))}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }, "test-eddy-voice").start()
    }

    // -------------------------------------------------------------------------
    // TAB 1: CÔNG VIỆC (WORK FOLLOW-UP & APPROVAL BOARD)
    // -------------------------------------------------------------------------
    private fun buildTasksTab() {
        val toolbar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        toolbar.addView(chipBtn("‹ Mặt ${profile.robot}", 0xFF192435.toInt(), 0xFF93C9FF.toInt(), true) {
            RobotState.openRobotFace(this)
        }, LinearLayout.LayoutParams(-2, dp(48)))
        toolbar.addView(TextView(this).apply {
            text = if (taskFilter == "notices") "Tin báo" else if (taskFilter == "saved") "Đọc sau" else "Công việc"
            setTextColor(getColor(R.color.ink))
            textSize = if (compactLandscape) 21f else 18f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val toggle = chipBtn(if (addingTask) "Thu gọn" else "+ Thêm việc", 0xFF134D78.toInt(), 0xFFDAEFFF.toInt(), true) {
            addingTask = !addingTask
            selectPage(TAB_TASKS)
        }
        toolbar.addView(toggle, LinearLayout.LayoutParams(-2, dp(48)))
        content.addView(toolbar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        approvalContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(approvalContainer)
        renderApprovalCard()

        content.addView(chipBtn("Việc Muse  ·  Tiến độ và chế độ báo", 0xFF16324F.toInt(), 0xFF8DD9FF.toInt(), true) {
            MuseWork.show(this)
        }, LinearLayout.LayoutParams(-1, dp(48)))

        // Quick Add + Delegate box
        val addCard = Ui.card(this)
        taskInput = Ui.field(this, "Việc cần nhớ hoặc giao cho ${profile.robot}…", false).apply {
            setText(taskDraft)
        }
        addCard.addView(taskInput)
        val addBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        addBtns.addView(
            chipBtn("+ Lưu việc", 0xFF2563EB.toInt(), 0xFFFFFFFF.toInt(), bold = true) {
                val txt = taskInput?.text?.toString()?.trim().orEmpty()
                if (txt.isEmpty()) {
                    Toast.makeText(this, "Nhập nội dung công việc trước nhé", Toast.LENGTH_SHORT).show()
                    return@chipBtn
                }
                if (DeskBoardStore.upsertTask(this, title = txt, status = "todo", source = "user") == null) {
                    boardWriteFailed()
                    return@chipBtn
                }
                taskDraft = ""
                taskInput?.setText("")
            },
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) },
        )
        addBtns.addView(
            chipBtn("Giao Eddy làm ngay", 0xFF22C55E.toInt(), 0xFF052E16.toInt(), bold = true) {
                val txt = taskInput?.text?.toString()?.trim().orEmpty()
                if (txt.isEmpty()) {
                    Toast.makeText(this, "Nhập việc muốn giao Eddy trước nhé", Toast.LENGTH_SHORT).show()
                    return@chipBtn
                }
                if (MuseWork.delegate(this, txt)) {
                    taskDraft = ""
                    taskInput?.setText("")
                }
            },
            LinearLayout.LayoutParams(0, dp(42), 1.3f),
        )
        addCard.addView(addBtns)
        addCard.visibility = if (addingTask) View.VISIBLE else View.GONE
        content.addView(addCard)

        // Filter bar
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val filters = listOf(
            "open" to "Đang mở",
            "saved" to "Đọc sau",
            "notices" to "Tin báo",
            "pending_approval" to "Cần xem",
            "in_progress" to "Đang làm",
            "todo" to "Cần làm",
            "done" to "Đã xong",
            "all" to "Tất cả",
        )
        for ((key, label) in filters) {
            val selected = taskFilter == key
            filterRow.addView(
                chipBtn(
                    label,
                    if (selected) 0xFF38BDF8.toInt() else 0xFF1B202C.toInt(),
                    if (selected) 0xFF041422.toInt() else 0xFFCBD5E1.toInt(),
                    bold = selected,
                ) {
                    taskFilter = key
                    selectPage(TAB_TASKS)
                }.apply { isSelected = selected },
                LinearLayout.LayoutParams(-2, dp(44)).apply { marginEnd = dp(6) },
            )
        }
        content.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filterRow)
            post {
                val chip = (0 until filterRow.childCount).map { filterRow.getChildAt(it) }.firstOrNull { it.isSelected }
                if (chip != null && chip.right > width) scrollTo(chip.right - width + dp(8), 0)
            }
        })

        taskListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(taskListContainer)
        renderTaskList()
        if (taskFilter == "notices") {
            val latest = DeskBoardStore.listTasks(this, "notices").firstOrNull()?.updatedAt ?: return
            taskListContainer?.post {
                if (page == TAB_TASKS && taskFilter == "notices" && taskListContainer?.isShown == true) {
                    DeskBoardStore.openedNotices(this, latest)
                }
            }
        }
    }

    private fun renderApprovalCard() {
        val box = approvalContainer ?: return
        box.removeAllViews()
        if (!RobotState.approvalPending) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xF2241905.toInt(), 0xFFFBBF24.toInt(), 16, strokeDp = 2)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        }
        card.addView(TextView(this).apply {
            text = (RobotState.approvalTitle.ifBlank { "CẦN ANH DUYỆT QUYỀN" }).uppercase()
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFFBBF24.toInt())
        })
        card.addView(TextView(this).apply {
            text = RobotState.approvalText.ifBlank { "Eddy đang chờ anh duyệt lệnh!" }
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, dp(4), 0, dp(10))
        })
        val shown = RobotState.approval ?: return
        val isPcApproval = shown.pcId.isNotEmpty()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun decide(approve: Boolean) {
            RobotState.decide(this, shown, approve) { _, msg ->
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
        if (!shown.reviewOnly) row.addView(
            chipBtn("✓ Duyệt một lần", 0xFF22C55E.toInt(), 0xFF052E16.toInt(), bold = true) {
                decide(true)
            },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) },
        )
        if (!shown.reviewOnly) row.addView(
            chipBtn("✕ Từ chối", 0xFFEF4444.toInt(), 0xFFFFFFFF.toInt(), bold = true) { decide(false) },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) },
        )
        if (!shown.reviewOnly) row.addView(
            chipBtn("Bấm để nói", 0xFF82C4FF.toInt(), 0xFF041625.toInt(), bold = true) { askByVoice(shown) },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) },
        )
        if (!isPcApproval) {
            row.addView(
                chipBtn("Mở Muse", 0xFFFBBF24.toInt(), 0xFF1A1200.toInt(), bold = true) {
                    RobotNotificationListener.openMuseApprovalCard(this)
                },
                LinearLayout.LayoutParams(0, dp(40), 0.9f),
            )
        }
        card.addView(row)
        box.addView(card)
    }

    private fun renderTaskList() {
        val box = taskListContainer ?: return
        box.removeAllViews()
        val items = DeskBoardStore.listTasks(this, taskFilter)
        if (items.isEmpty()) {
            box.addView(Ui.bodyText(this, 14f).apply {
                text = when (taskFilter) {
                    "open" -> "Anh đã xử lý hết việc. Chọn Thêm việc hoặc giữ một tin báo để theo dõi."
                    "notices" -> "Chưa có tin báo. Khi có tin cần theo dõi, chọn Giữ làm việc."
                    "saved" -> "Chưa có bài. Trong Chrome, chọn Lưu để đọc sau rồi mở lại ở đây."
                    else -> "Chưa có mục nào trong phần này."
                }
                setTextColor(getColor(R.color.ink_dim))
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
            return
        }
        for (item in items) {
            val notice = DeskPolicy.isNotice(item)
            val detail = item.displayDetail()
            val article = item.article
            val (badge, badgeColor) = if (notice) {
                (if (item.source == "approval" || item.status == "pending_approval") "LỊCH SỬ DUYỆT" else "TIN BÁO") to 0xFF94A3B8.toInt()
            } else if (article != null && item.status != "done") {
                "ĐỌC SAU" to 0xFF7DD3FC.toInt()
            } else when (item.status) {
                "pending_approval" -> "CẦN XEM" to 0xFFFBBF24.toInt()
                "in_progress" -> "ĐANG LÀM" to 0xFF60A5FA.toInt()
                "done" -> "ĐÃ XONG" to 0xFF4ADE80.toInt()
                else -> "CẦN LÀM" to 0xFF38BDF8.toInt()
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = pillBg(0xFF141821.toInt(), if (!notice && item.status == "pending_approval") 0xFFFBBF24.toInt() else 0xFF252B3B.toInt(), 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(TextView(this).apply {
                text = badge
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(badgeColor)
                setPadding(0, 0, dp(10), 0)
            })
            head.addView(TextView(this).apply {
                text = timeFmt.format(Date(item.updatedAt))
                textSize = 11f
                setTextColor(0xFF64748B.toInt())
            })
            card.addView(head)

            card.addView(TextView(this).apply {
                text = item.title
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (item.status == "done") 0xFF94A3B8.toInt() else 0xFFF8FAFC.toInt())
                setPadding(0, dp(4), 0, if (detail.isNotBlank()) dp(2) else dp(6))
            })
            if (detail.isNotBlank() && detail != item.title) {
                card.addView(TextView(this).apply {
                    text = detail
                    textSize = 13f
                    setTextColor(0xFFCBD5E1.toInt())
                    maxLines = 3
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setOnClickListener { maxLines = if (maxLines == 3) Int.MAX_VALUE else 3 }
                    setPadding(0, 0, 0, dp(8))
                })
            }

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val nextStatus = if (item.status == "done") "todo" else "done"
            if (article != null && item.status != "done") {
                row.addView(chipBtn("Nghe bài", 0xFF93D6FF.toInt(), 0xFF072336.toInt(), true) {
                    val options = arrayOf("Nghe tóm tắt", "Đọc nội dung", "Nghe rồi mở mic")
                    AlertDialog.Builder(this).setTitle("Gửi bài đã lưu cho Muse")
                        .setItems(options) { _, index ->
                            val result = DeskReading.receive(applicationContext, JSONObject()
                                .put("saved_id", item.id).put("saved_at", item.updatedAt)
                                .put("mode", listOf("read", "full", "call")[index]))
                            if (!result.optBoolean("ok")) Toast.makeText(this, result.optString("error"), Toast.LENGTH_LONG).show()
                        }
                        .setNegativeButton("Hủy", null).show()
                }, LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) })
            }
            row.addView(
                chipBtn(
                    if (notice) "Giữ làm việc" else if (item.status == "done") "Mở lại" else "✓ Đã xong",
                    if (item.status == "done") 0xFF1E293B.toInt() else 0xFF14532D.toInt(),
                    if (item.status == "done") 0xFFCBD5E1.toInt() else 0xFF4ADE80.toInt(),
                ) {
                    val changed = if (notice) DeskBoardStore.keepAsTask(this, item.id)
                        else DeskBoardStore.setTaskStatus(this, item.id, nextStatus)
                    if (!changed) boardWriteFailed()
                },
                LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) },
            )
            if (article == null) row.addView(
                chipBtn("Hỏi Eddy", 0xFF1E3A5F.toInt(), 0xFF7DD3FC.toInt()) {
                    sendToEddyBackground(
                        "Cập nhật giúp anh tiến độ việc này (id=${item.id}): ${item.title}. ${item.detail}",
                        "Đã gửi hỏi Eddy — xem trả lời ở Chat hoặc chờ Eddy báo!",
                    )
                },
                LinearLayout.LayoutParams(-2, dp(48)).apply { marginEnd = dp(8) },
            )
            row.addView(
                chipBtn("Xóa", 0xFF2B1B1E.toInt(), 0xFFFCA5A5.toInt()) {
                    AlertDialog.Builder(this)
                        .setTitle("Xóa mục này khỏi điện thoại?")
                        .setMessage(item.title)
                        .setNegativeButton("Giữ lại", null)
                        .setPositiveButton("Xóa") { _, _ ->
                            if (!DeskBoardStore.deleteTask(this, item.id)) boardWriteFailed()
                        }
                        .show()
                },
                LinearLayout.LayoutParams(-2, dp(48)),
            )
            card.addView(row)
            box.addView(card)
        }
    }

    private fun boardWriteFailed() {
        Toast.makeText(this, "Chưa lưu được thay đổi. Kiểm tra danh sách việc và dung lượng điện thoại.", Toast.LENGTH_LONG).show()
    }

    // -------------------------------------------------------------------------
    // TAB 2: AUTOMATION & NOTES
    // -------------------------------------------------------------------------
    private fun buildAutomationTab() {
        content.addView(Ui.twoToneTitle(this, "Bảng", " Automation", 24f))
        content.addView(Ui.bodyText(this, 13f).apply {
            text = "Theo dõi các lịch tự động của Eddy, note quy trình cần tự động hóa và quy tắc chạy trên điện thoại."
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(2), 0, dp(10))
        })

        val addCard = Ui.card(this)
        autoNameInput = Ui.field(this, "Tên automation (vd: Tóm tắt task 8h sáng)").apply { setText(autoNameDraft) }
        autoScheduleInput = Ui.field(this, "Lịch / điều kiện (vd: 08:00 mỗi ngày)").apply { setText(autoScheduleDraft) }
        autoDescInput = Ui.field(this, "Ghi chú chi tiết việc Eddy cần tự động làm…", true).apply { setText(autoDescDraft) }
        addCard.addView(autoNameInput)
        addCard.addView(autoScheduleInput)
        addCard.addView(autoDescInput)
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        btns.addView(
            chipBtn("+ Lưu ghi chú", 0xFF2563EB.toInt(), 0xFFFFFFFF.toInt(), bold = true) {
                val n = autoNameInput?.text?.toString()?.trim().orEmpty()
                if (n.isEmpty()) {
                    Toast.makeText(this, "Nhập tên automation trước nhé", Toast.LENGTH_SHORT).show()
                    return@chipBtn
                }
                val s = autoScheduleInput?.text?.toString()?.trim().orEmpty()
                val d = autoDescInput?.text?.toString()?.trim().orEmpty()
                DeskBoardStore.upsertAutomation(this, name = n, schedule = s, description = d)
                autoNameDraft = ""; autoScheduleDraft = ""; autoDescDraft = ""
                autoNameInput?.setText(""); autoScheduleInput?.setText(""); autoDescInput?.setText("")
            },
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) },
        )
        btns.addView(
            chipBtn("Giao Eddy thiết lập lịch", 0xFF22C55E.toInt(), 0xFF052E16.toInt(), bold = true) {
                val n = autoNameInput?.text?.toString()?.trim().orEmpty()
                if (n.isEmpty()) {
                    Toast.makeText(this, "Nhập tên automation trước nhé", Toast.LENGTH_SHORT).show()
                    return@chipBtn
                }
                val s = autoScheduleInput?.text?.toString()?.trim().orEmpty()
                val d = autoDescInput?.text?.toString()?.trim().orEmpty()
                val item = DeskBoardStore.upsertAutomation(this, name = n, schedule = s, description = d)
                autoNameDraft = ""; autoScheduleDraft = ""; autoDescDraft = ""
                autoNameInput?.setText(""); autoScheduleInput?.setText(""); autoDescInput?.setText("")
                sendToEddyBackground(
                    "Hãy thiết lập automation này cho anh (id=${item.id}): Tên='$n', Lịch='$s', Mô tả='$d'. Khi tới lịch hãy gọi robot.announce đọc bằng giọng thật của em trên điện thoại và cập nhật trạng thái bằng desk.automation_upsert.",
                    "Đã gửi yêu cầu tạo automation cho Eddy!",
                )
            },
            LinearLayout.LayoutParams(0, dp(42), 1.35f),
        )
        addCard.addView(btns)
        content.addView(addCard)

        content.addView(Ui.sectionTitle(this, "Việc tự động của Eddy & Ghi chú"))
        autoListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(autoListContainer)
        renderAutomationList()

        content.addView(Ui.sectionTitle(this, "Quy tắc cục bộ trên điện thoại"))
        localAutoContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(localAutoContainer)
        loadLocalAutomations()
    }

    private fun renderAutomationList() {
        val box = autoListContainer ?: return
        box.removeAllViews()
        val items = DeskBoardStore.listAutomations(this)
        if (items.isEmpty()) {
            box.addView(Ui.bodyText(this, 14f).apply {
                text = "Chưa có ghi chú automation nào. Anh có thể thêm ở trên hoặc bảo Eddy đồng bộ các lịch tự động lên đây (desk.automation_upsert)."
                setTextColor(getColor(R.color.ink_dim))
                setPadding(dp(4), dp(6), dp(4), dp(10))
            })
            return
        }
        for (item in items) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = pillBg(0xFF141821.toInt(), if (item.enabled) 0xFF1E3A5F.toInt() else 0xFF252B3B.toInt(), 14)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(TextView(this).apply {
                text = if (item.enabled) "● ĐANG BẬT" else "○ TẠM DỪNG"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (item.enabled) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
                setPadding(0, 0, dp(10), 0)
            })
            head.addView(TextView(this).apply {
                text = item.schedule
                textSize = 12f
                setTextColor(0xFF7DD3FC.toInt())
            })
            card.addView(head)

            card.addView(TextView(this).apply {
                text = item.name
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xFFF8FAFC.toInt())
                setPadding(0, dp(4), 0, dp(2))
            })
            if (item.description.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = item.description
                    textSize = 13f
                    setTextColor(0xFFCBD5E1.toInt())
                    setPadding(0, 0, 0, dp(4))
                })
            }
            if (item.lastResult.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = "Lần chạy gần nhất (${timeFmt.format(Date(item.updatedAt))}): ${item.lastResult}"
                    textSize = 12f
                    setTextColor(0xFF94A3B8.toInt())
                    setPadding(0, 0, 0, dp(6))
                })
            }

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
            row.addView(
                chipBtn(if (item.enabled) "Tạm dừng" else "Bật lại", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) {
                    DeskBoardStore.toggleAutomation(this, item.id)
                },
                LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) },
            )
            row.addView(
                chipBtn("Chạy ngay với Eddy", 0xFF1E3A5F.toInt(), 0xFF7DD3FC.toInt()) {
                    sendToEddyBackground(
                        "Hãy chạy ngay automation '${item.name}' (${item.description}) rồi báo kết quả cho anh bằng robot.announce và cập nhật desk.automation_upsert(id='${item.id}').",
                        "Đã nhắc Eddy chạy automation!",
                    )
                },
                LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) },
            )
            row.addView(
                chipBtn("Xóa", 0xFF2B1B1E.toInt(), 0xFFFCA5A5.toInt()) {
                    DeskBoardStore.deleteAutomation(this, item.id)
                },
                LinearLayout.LayoutParams(-2, dp(36)),
            )
            card.addView(row)
            box.addView(card)
        }
    }

    private fun loadLocalAutomations() {
        val box = localAutoContainer ?: return
        box.removeAllViews()
        box.addView(Ui.bodyText(this, 13f).apply {
            text = "Pin 24/7 sẵn event ổ cắm thông minh: battery.charge_high (78%) & battery.charge_low (35%)."
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, 0, 0, dp(6))
        })
        LocalClient.execute(this, "automation.list", JSONObject()) { res ->
            if (page != TAB_AUTO) return@execute
            val arr = res.optJSONObject("payload")?.optJSONArray("automations") ?: JSONArray()
            if (arr.length() == 0) {
                box.addView(Ui.bodyText(this, 13f).apply {
                    text = "Chưa có scene cục bộ nào trên điện thoại."
                    setTextColor(0xFF64748B.toInt())
                })
                return@execute
            }
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val id = r.optString("id")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pillBg(0xFF141821.toInt(), 0xFF252B3B.toInt(), 12)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
                }
                row.addView(TextView(this).apply {
                    text = "$id  (${r.optString("event", "thủ công")})"
                    textSize = 14f
                    setTextColor(0xFFE2E8F0.toInt())
                }, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(
                    chipBtn("Chạy", 0xFF14532D.toInt(), 0xFF4ADE80.toInt()) {
                        LocalClient.execute(this, "automation.run", JSONObject().put("id", id)) { out ->
                            Toast.makeText(this, if (out.optBoolean("ok")) "Đã chạy $id" else "Lỗi chạy $id", Toast.LENGTH_SHORT).show()
                        }
                    },
                    LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(6) },
                )
                row.addView(
                    chipBtn("Xóa", 0xFF2B1B1E.toInt(), 0xFFFCA5A5.toInt()) {
                        LocalClient.execute(this, "automation.delete", JSONObject().put("id", id)) {
                            loadLocalAutomations()
                        }
                    },
                    LinearLayout.LayoutParams(-2, dp(34)),
                )
                box.addView(row)
            }
        }
    }

    // -------------------------------------------------------------------------
    // TAB 4: CÀI ĐẶT & CHẨN ĐOÁN
    // -------------------------------------------------------------------------
    private fun buildSettingsTab() {
        content.addView(Ui.twoToneTitle(this, "Cài đặt", " & Hệ thống", 24f))
        content.addView(Ui.bodyText(this, 13f).apply {
            text = "Cấu hình Hey Eddy, Full-duplex, ghép đôi Muse và kiểm tra sức khỏe thiết bị."
            setTextColor(getColor(R.color.ink_dim))
            setPadding(0, dp(2), 0, dp(12))
        })
        content.addView(
            Ui.actions(
                this,
                action(R.string.settings_title, true, false) { startActivity(Intent(this, SettingsActivity::class.java)) },
                action(R.string.diagnostics, command = false) { startActivity(Intent(this, ProbeActivity::class.java)) },
            ),
        )
        content.addView(Ui.sectionTitle(this, "Kiểm tra nhanh quyền & cảm biến"))
        content.addView(
            Ui.actions(
                this,
                chipBtn("Quyền điều khiển app", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) { run("phone.status") },
                chipBtn("Đọc cảm biến & Pin", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) { run("sensors.read") },
            ),
        )
        content.addView(
            Ui.actions(
                this,
                chipBtn("Thông báo gần đây", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) { run("phone.notifications", JSONObject().put("limit", 10)) },
                chipBtn("Chụp màn hình SoM", 0xFF1E293B.toInt(), 0xFF4ADE80.toInt()) { run("phone.screenshot", JSONObject().put("annotate", true)) },
            ),
        )
        content.addView(
            Ui.actions(
                this,
                chipBtn("Trạng thái khuôn mặt", 0xFF1E293B.toInt(), 0xFF7DD3FC.toInt()) { run("robot.face_status") },
                chipBtn("Trạng thái kết nối", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) { run("device.status") },
            ),
        )
        resultArea()
    }

    // -------------------------------------------------------------------------
    // SHARED HELPERS
    // -------------------------------------------------------------------------
    private fun pillBg(fill: Int, stroke: Int, radiusDp: Int, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(strokeDp), stroke)
        }

    private fun chipBtn(label: String, bg: Int, fg: Int, bold: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            if (bold) setTypeface(null, Typeface.BOLD)
            setTextColor(fg)
            background = pillBg(bg, Color.TRANSPARENT, 12)
            setPadding(dp(12), 0, dp(12), 0)
            minWidth = 0
            setOnClickListener { onClick() }
        }

    private fun action(label: Int, primary: Boolean = false, command: Boolean = true, block: () -> Unit): Button {
        val button = if (primary) Ui.primaryButton(this, getString(label)) else Ui.secondaryButton(this, getString(label))
        button.setOnClickListener { block() }
        if (command) {
            commandButtons.add(button)
            button.isEnabled = !busy
        }
        return button
    }

    private fun sendToEddyBackground(prompt: String, toastOk: String) {
        Toast.makeText(this, "Đang gửi cho ${profile.robot}…", Toast.LENGTH_SHORT).show()
        Thread({
            val ok = try {
                Startup.ensurePython(applicationContext)
                val raw = Python.getInstance().getModule("androidtv.chat")
                    .callAttr("send_json", prompt, null)
                    .toString()
                JSONObject(raw).optBoolean("ok", true)
            } catch (_: Exception) {
                false
            }
            handler.post {
                Toast.makeText(this, if (ok) toastOk else "Chưa gửi được — kiểm tra kết nối Muse", Toast.LENGTH_SHORT).show()
            }
        }, "desk-send-eddy").start()
    }

    private fun resultArea() {
        content.addView(Ui.sectionTitle(this, getString(R.string.result_title)))
        resultView = Ui.bodyText(this, 14f).apply {
            setText(R.string.result_empty)
            setTextColor(getColor(R.color.ink_dim))
        }.also { content.addView(it) }
        val expand = action(R.string.control_details, command = false) {
            details?.let { it.visibility = if (it.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }
        content.addView(expand)
        details = Ui.monoBlock(this).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, 0)
        }.also { content.addView(it) }
        lastResult?.let { show(it) }
    }

    private fun updateConnection() {
        val state = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
        val textVal = when (state) {
            "connected" -> "Đã nối Muse"
            "unpaired" -> "Chưa ghép Muse"
            "reconnecting" -> "Đang kết nối lại…"
            "stopped", "stopping" -> if (java.io.File(filesDir, "musegadget/pairing.json").isFile)
                "${profile.robot} đã dừng" else "Chưa ghép Muse"
            "error" -> "Lỗi kết nối"
            else -> "Đang nối Muse…"
        }
        if (connection.text.toString() != textVal) connection.text = textVal
        homeState?.let { if (it.text.toString() != textVal) it.text = textVal }
        val color = getColor(when (state) { "connected" -> R.color.ok; "error" -> R.color.bad; else -> R.color.ink_dim })
        connection.setTextColor(color)
        serviceButton?.text = getString(if (GadgetService.lastState in listOf("stopped", "error")) R.string.probe_start_service else R.string.stop_service)
        if (page == TAB_ROBOT) updateRobotToggles()
    }

    private fun run(command: String, params: JSONObject = JSONObject(), after: ((JSONObject) -> Unit)? = null) {
        if (busy) return
        busy = true
        commandButtons.forEach { it.isEnabled = false }
        resultView?.text = getString(R.string.control_working)
        LocalClient.execute(this, command, params) { result ->
            busy = false
            commandButtons.forEach { it.isEnabled = true }
            show(result)
            after?.invoke(result)
        }
    }

    private fun show(result: JSONObject) {
        lastResult = result
        details?.text = result.toString(2).take(16000)
        val ok = result.optBoolean("ok")
        resultView?.text = if (ok) "Hoàn thành — bấm Result details để xem chi tiết." else "Lỗi: ${result.optString("error")}"
        resultView?.setTextColor(getColor(if (ok) R.color.ok else R.color.bad))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean { WakeWord.userActed(this, event); return super.dispatchKeyEvent(event) }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean { WakeWord.userActed(this, event); return super.dispatchTouchEvent(event) }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        WakeWord.openedFromNotice(this, intent)
        if (intent.hasExtra("page")) {
            addingTask = false
            taskFilter = intent.getStringExtra("taskFilter") ?: "open"
            selectPage(intent.getIntExtra("page", TAB_ROBOT))
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        rememberFields()
        chat.snapshot()
        out.putInt("page", page)
        out.putString("taskFilter", taskFilter)
        out.putString("taskDraft", taskDraft)
        out.putBoolean("addingTask", addingTask)
        out.putString("autoNameDraft", autoNameDraft)
        out.putString("autoScheduleDraft", autoScheduleDraft)
        out.putString("autoDescDraft", autoDescDraft)
        super.onSaveInstanceState(out)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == REQUEST_FACE_MODEL) {
            if (result == RESULT_OK) data?.data?.let(::importFaceModel)
            return
        }
        chat.onResult(request, result, data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == ChatPage.REQUEST_MIC && page == TAB_CHAT) {
            chat.onMicPermission(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
        }
    }

    override fun onStart() {
        super.onStart()
        DeskBoardStore.observe(boardObserver)
        RobotState.observe(stateObserver)
        PomodoroTimer.observe(stateObserver)
        if (page == TAB_TASKS) { renderApprovalCard(); renderTaskList() }
        if (page == TAB_CHAT) chat.resumeLive()
    }

    private var voiceDecision: ApprovalVoiceDialog? = null

    private fun askByVoice(card: RobotState.Approval) {
        voiceDecision?.close()
        voiceDecision = ApprovalVoiceDialog(this, card).also { it.show() }
    }

    override fun onStop() {
        DeskBoardStore.unobserve(boardObserver)
        RobotState.unobserve(stateObserver)
        PomodoroTimer.unobserve(stateObserver)
        chat.cancelRecording()
        chat.pauseLive()
        super.onStop()
    }

    override fun onDestroy() {
        chat.detach()
        if (!isChangingConfigurations) chat.destroyed()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
        if (page == TAB_ROBOT) {
            updateRobotToggles()
        } else if (page == TAB_TASKS) {
            renderApprovalCard()
            renderTaskList()
        } else if (page == TAB_AUTO) {
            renderAutomationList()
        }
    }

    override fun onPause() {
        voiceDecision?.close()
        voiceDecision = null
        pairingDialog?.dismiss()
        handler.removeCallbacks(refresh)
        super.onPause()
    }
}
