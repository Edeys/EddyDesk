package ai.muse.gadgeteverywhere

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.chaquo.python.Python
import org.json.JSONObject
import ai.muse.gadgeteverywhere.Ui.dp

/**
 * Full-screen landscape pure-black (#000000) OLED Desk Robot station for Pixel 4.
 * - Continuous pixel-shift eyes + auto-dim after idle (OLED burn-in protection)
 * - Proximity wave-to-wake (hand wave brightens face & greets)
 * - Live Eddy status / proactive reply bubble / 1-tap Approval banner -> opens Muse from Meta
 * - Auto-hiding quick dock: Call Eddy, Video, Quick Snap, Open Muse, Proactive TTS toggle, Controls
 */
class RobotFaceActivity : Activity(), SensorEventListener {
    private lateinit var profile: DeskProfile
    private lateinit var faceView: RobotFaceView
    private lateinit var bannerBox: LinearLayout
    private lateinit var bannerHeader: TextView
    private lateinit var bannerText: TextView
    private lateinit var bannerScroll: ScrollView
    private lateinit var bannerActions: LinearLayout
    private lateinit var approveNowBtn: Button
    private lateinit var denyNowBtn: Button
    private lateinit var openMuseBtn: Button
    private lateinit var voiceDecisionBtn: Button
    private lateinit var replyCallBtn: Button
    private lateinit var pauseReadingBtn: Button
    private lateinit var replayReadingBtn: Button
    private lateinit var inCallSnapBtn: Button
    private var shownApproval: RobotState.Approval? = null
    private var shownReadingId = ""
    private val countdown = object : Runnable {
        override fun run() {
            val card = shownApproval ?: return
            if (card !== RobotState.approval || card.pcId.isEmpty() || approvalBusy) return
            val left = (card.expiresAt - System.currentTimeMillis()).coerceAtLeast(0L)
            val queued = PcApprovalBroker.pendingQueueCount()
            val extra = if (queued > 0) "  ·  +$queued chờ" else ""
            bannerHeader.text = card.title.uppercase() + "  ·  " + ((left + 999L) / 1000L) + " giây" + extra
            if (left > 0L) main.postDelayed(this, minOf(left, 1000L))
        }
    }
    private lateinit var bargeInBtn: Button
    private lateinit var hangUpBtn: Button
    private lateinit var dismissBtn: Button
    private lateinit var moodStripWrap: HorizontalScrollView
    private lateinit var pomoStripWrap: HorizontalScrollView
    private lateinit var micStripWrap: HorizontalScrollView
    private lateinit var dockWrap: LinearLayout
    private lateinit var pomoDockBtn: Button
    private lateinit var pomoPauseBtn: Button
    private lateinit var pomoAddBtn: Button
    private lateinit var pomoStopBtn: Button
    private lateinit var micFilterBtn: Button
    private lateinit var micUnmuteBtn: Button
    private var approvalBusy = false

    private val main = Handler(Looper.getMainLooper())
    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var lightSensor: Sensor? = null
    private lateinit var presenceMonitor: DeskPresenceMonitor
    private var ambientLux: Float = 80f
    private var wasNear = false
    private var lastWaveMs = 0L
    private var dockVisible = false
    private var moodStripVisible = false
    private var pomoStripVisible = false
    private var micStripVisible = false
    private var swallowVolUp = false
    private var swallowVolDown = false
    private var currentBrightness = -1f

    private val hideDockRunnable = Runnable { setDockVisible(false) }
    private val observer: () -> Unit = { renderState() }
    private val boardObserver: () -> Unit = { faceView.refreshBriefNow() }
    private val dimmer = object : Runnable {
        override fun run() {
            updateBrightness()
            main.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
        )
        window.decorView.setBackgroundColor(Color.BLACK)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        val faceGestures = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    RobotState.touchActivity()
                    brightenNow()
                    if (CallSession.isLive() && !CallSession.isVideo && CallSession.state == "speaking") {
                        CallSession.bargeIn()
                        return true
                    }
                    if (!dockVisible && !CallSession.isActive() && !RobotState.approvalPending && !DeskReading.current.active) {
                        when (val target = faceView.shortcutAt(e.x, e.y)) {
                            "open", "notices", "saved" -> { showControls(target); return true }
                            "work" -> { MuseWork.show(this@RobotFaceActivity); return true }
                            "unmute" -> {
                                WakeWord.unmute()
                                Toast.makeText(this@RobotFaceActivity, "Đã bật lại nghe chờ Hey Eddy", Toast.LENGTH_SHORT).show()
                                return true
                            }
                            "call" -> { launchCall(video = false); return true }
                        }
                    }
                    return faceView.performClick()
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    RobotState.touchActivity()
                    brightenNow()
                    if (!CallSession.isLive() && !RobotState.approvalPending) {
                        RobotState.setFace(RobotState.Mood.HAPPY, "", ttlMs = 4500L)
                    }
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    val dx = (e2.x) - (e1?.x ?: e2.x)
                    if (kotlin.math.abs(dx) > dp(72) && !CallSession.isLive() && !RobotState.approvalPending) {
                        RobotState.touchActivity()
                        brightenNow()
                        val order = listOf(
                            RobotState.Mood.IDLE,
                            RobotState.Mood.LISTENING,
                            RobotState.Mood.THINKING,
                            RobotState.Mood.SPEAKING,
                            RobotState.Mood.HAPPY,
                            RobotState.Mood.APPROVAL,
                            RobotState.Mood.SLEEP,
                        )
                        val curIdx = order.indexOf(RobotState.mood).let { if (it < 0) 0 else it }
                        val step = if (dx > 0) 1 else -1
                        val next = order[(curIdx + step + order.size) % order.size]
                        RobotState.setFace(next, "", ttlMs = 0L)
                        return true
                    }
                    return false
                }
            },
        )
        profile = DeskProfile.read(this)
        faceView = RobotFaceView(this).apply {
            gestures = faceGestures
            contentDescription = "Hiện hoặc ẩn các nút điều khiển ${profile.robot}"
            setOnClickListener {
                if (!RobotState.approvalPending && !CallSession.isActive() && !DeskReading.current.active)
                    setDockVisible(!dockVisible)
            }
        }
        root.addView(faceView, FrameLayout.LayoutParams(-1, -1))

        // Bottom overlay container (banner + auto-hiding dock)
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            setPadding(dp(28), dp(12), dp(28), dp(18))
        }

        bannerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = pillBg(0xE614161D.toInt(), 0xFF2C3140.toInt(), dp(18))
            setPadding(dp(22), dp(14), dp(22), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        }
        bannerHeader = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFFBBF24.toInt())
            letterSpacing = 0.08f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(4))
        }
        bannerBox.addView(bannerHeader)

        bannerText = TextView(this).apply {
            textSize = 17f
            setTextColor(0xFFF2F3F5.toInt())
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_HORIZONTAL
        }
        // Keep the buttons visible when a full approval or a larger system font needs more room.
        bannerScroll = ScrollView(this).apply { addView(bannerText) }
        bannerBox.addView(bannerScroll, LinearLayout.LayoutParams(-1, -2, 1f))

        bannerActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        approveNowBtn = dockButton("✓ Duyệt luôn", 0xFF22C55E.toInt(), 0xFF052E16.toInt()) {
            handleApprovalDecision(approve = true)
        }.apply { setTypeface(null, android.graphics.Typeface.BOLD) }
        denyNowBtn = dockButton("✕ Từ chối", 0xFFEF4444.toInt(), 0xFFFFFFFF.toInt()) {
            handleApprovalDecision(approve = false)
        }.apply { setTypeface(null, android.graphics.Typeface.BOLD) }
        voiceDecisionBtn = dockButton("Bấm để nói", 0xFF82C4FF.toInt(), 0xFF041625.toInt()) {
            if (!approvalBusy) shownApproval?.let { askByVoice(it) }
        }
        openMuseBtn = dockButton("Mở Muse", 0xFFFBBF24.toInt(), 0xFF1A1200.toInt()) {
            if (shownApproval !== RobotState.approval) return@dockButton
            if (!RobotNotificationListener.openMuseApprovalCard(this)) {
                Toast.makeText(this, "Không tìm thấy app Muse from Meta", Toast.LENGTH_SHORT).show()
            }
        }
        replyCallBtn = dockButton("Trả lời ${profile.robot}", 0xFF6EB4FF.toInt(), 0xFF0A1626.toInt()) {
            if (RobotState.approvalPending) return@dockButton
            if (shownReadingId.isNotEmpty()) DeskReading.control(shownReadingId, "stop")
            DeviceBridge.current?.media?.stopVoiceClip()
            RobotState.clearBanner(null)
            launchCall(video = false)
        }
        pauseReadingBtn = dockButton("Tạm dừng", 0xFF82C4FF.toInt(), 0xFF041625.toInt()) {
            DeskReading.control(shownReadingId, if (DeskReading.current.state == "paused") "resume" else "pause")
        }
        replayReadingBtn = dockButton("Đọc lại", 0xFF1C3449.toInt(), 0xFFE6F3FF.toInt()) {
            DeskReading.control(shownReadingId, "replay")
        }
        inCallSnapBtn = dockButton("Chụp xem", 0xFF4ADE80.toInt(), 0xFF062010.toInt()) {
            triggerInCallSnap()
        }
        bargeInBtn = dockButton("Ngắt lời", 0xFFF59E0B.toInt(), 0xFF101014.toInt()) {
            CallSession.bargeIn()
        }
        hangUpBtn = dockButton("Dừng thoại", 0xFFEF4444.toInt(), 0xFFFFFFFF.toInt()) {
            CallSession.hangUp()
        }
        dismissBtn = dockButton("Đóng", 0xFF262932.toInt(), 0xFFF2F3F5.toInt()) {
            if (shownApproval !== RobotState.approval) return@dockButton
            if (shownReadingId.isNotEmpty()) {
                DeskReading.control(shownReadingId, "stop")
            } else {
                if (shownApproval == null) {
                    DeviceBridge.current?.media?.stopVoiceClip()
                    DeviceBridge.current?.media?.stopSpeech()
                }
                RobotState.clearBanner(shownApproval)
            }
        }
        bannerActions.addView(approveNowBtn, pillParams())
        bannerActions.addView(denyNowBtn, pillParams())
        bannerActions.addView(voiceDecisionBtn, pillParams())
        bannerActions.addView(openMuseBtn, pillParams())
        bannerActions.addView(pauseReadingBtn, pillParams())
        bannerActions.addView(replayReadingBtn, pillParams())
        bannerActions.addView(replyCallBtn, pillParams())
        bannerActions.addView(inCallSnapBtn, pillParams())
        bannerActions.addView(bargeInBtn, pillParams())
        bannerActions.addView(hangUpBtn, pillParams())
        bannerActions.addView(dismissBtn, pillParams())
        bannerBox.addView(HorizontalScrollView(this).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            addView(bannerActions)
        })
        overlay.addView(bannerBox)

        // Mood Picker Strip (appears cleanly above the dock when tapping "Biểu cảm")
        val moodStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pillBg(0xEB10131A.toInt(), 0xFF334155.toInt(), dp(20))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val moodItems = listOf(
            Triple("Mặc định", RobotState.Mood.IDLE, 0xFF38BDF8.toInt()),
            Triple("Nghe", RobotState.Mood.LISTENING, 0xFF2DD4BF.toInt()),
            Triple("Nghĩ", RobotState.Mood.THINKING, 0xFFA78BFA.toInt()),
            Triple("Nói", RobotState.Mood.SPEAKING, 0xFF60A5FA.toInt()),
            Triple("Vui", RobotState.Mood.HAPPY, 0xFF4ADE80.toInt()),
            Triple("Cảnh báo", RobotState.Mood.APPROVAL, 0xFFFBBF24.toInt()),
            Triple("Ngủ Zzz", RobotState.Mood.SLEEP, 0xFF94A3B8.toInt()),
        )
        for ((label, m, tint) in moodItems) {
            moodStrip.addView(
                dockButton(label, 0xFF1B202C.toInt(), tint) {
                    if (!RobotState.approvalPending) RobotState.setFace(m, "", ttlMs = 0L)
                    setDockVisible(false)
                },
                pillParams(),
            )
        }
        moodStrip.addView(
            dockButton("Chào chủ động", 0xFF16324F.toInt(), 0xFF38BDF8.toInt()) {
                setDockVisible(false)
                triggerReturnGreeting()
            },
            pillParams(),
        )
        moodStripWrap = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(moodStrip)
        }
        overlay.addView(
            moodStripWrap,
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) },
        )

        // Pomodoro Preset Strip (appears above the dock when tapping "Pomodoro")
        val pomoStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pillBg(0xEB1A0F14.toInt(), 0xFFFB7185.toInt(), dp(20))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        pomoStrip.addView(
            dockButton("${profile.focusMinutes}p Tập trung", 0xFFFB7185.toInt(), 0xFF1F050B.toInt()) {
                PomodoroTimer.startFocus(this, profile.focusMinutes, "Tập trung sâu")
                setDockVisible(false)
            }.apply { setTypeface(null, android.graphics.Typeface.BOLD) },
            pillParams(),
        )
        pomoStrip.addView(
            dockButton("45p Sâu", 0xFF2B1620.toInt(), 0xFFFDA4AF.toInt()) {
                PomodoroTimer.startFocus(this, 45, "Tập trung sâu")
                setDockVisible(false)
            },
            pillParams(),
        )
        pomoStrip.addView(
            dockButton("15p Nhanh", 0xFF261A10.toInt(), 0xFFFDBA74.toInt()) {
                PomodoroTimer.startFocus(this, 15, "Sprint nhanh")
                setDockVisible(false)
            },
            pillParams(),
        )
        pomoStrip.addView(
            dockButton("Nghỉ 5p", 0xFF0E291A.toInt(), 0xFF4ADE80.toInt()) {
                PomodoroTimer.startBreak(this, 5)
                setDockVisible(false)
            },
            pillParams(),
        )
        pomoPauseBtn = dockButton("Tạm dừng", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) {
            if (PomodoroTimer.phase == PomodoroTimer.Phase.PAUSED) {
                PomodoroTimer.resume()
            } else {
                PomodoroTimer.pause()
            }
            scheduleDockHide()
        }
        pomoAddBtn = dockButton("+5p", 0xFF132238.toInt(), 0xFF38BDF8.toInt()) {
            PomodoroTimer.addMinutes(5)
            scheduleDockHide()
        }
        pomoStopBtn = dockButton("Dừng", 0xFF33151B.toInt(), 0xFFFCA5A5.toInt()) {
            PomodoroTimer.stop()
            setDockVisible(false)
        }
        pomoStrip.addView(pomoPauseBtn, pillParams())
        pomoStrip.addView(pomoAddBtn, pillParams())
        pomoStrip.addView(pomoStopBtn, pillParams())
        pomoStripWrap = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(pomoStrip)
        }
        overlay.addView(
            pomoStripWrap,
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) },
        )

        // Mic & Meeting Mute Strip (appears above the dock when tapping "Mic: ...")
        val micStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pillBg(0xEB101624.toInt(), 0xFF334E6B.toInt(), dp(20))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        micUnmuteBtn = dockButton("Bật mic ngay", 0xFF22C55E.toInt(), 0xFF052E16.toInt()) {
            WakeWord.unmute()
            Toast.makeText(this, "Đã bật lại nghe chờ Hey Eddy", Toast.LENGTH_SHORT).show()
            setDockVisible(false)
        }.apply {
            setTypeface(null, android.graphics.Typeface.BOLD)
            visibility = View.GONE
        }
        micStrip.addView(micUnmuteBtn, pillParams())
        micStrip.addView(dockButton("Tắt mic 30p", 0xFF3A2812.toInt(), 0xFFFFD296.toInt()) {
            WakeWord.muteFor(30 * 60_000L)
            Toast.makeText(this, "Đã tắt mic & báo chủ động trong 30 phút", Toast.LENGTH_SHORT).show()
            setDockVisible(false)
        }, pillParams())
        micStrip.addView(dockButton("Tắt mic 1h", 0xFF3A2812.toInt(), 0xFFFFD296.toInt()) {
            WakeWord.muteFor(60 * 60_000L)
            Toast.makeText(this, "Đã tắt mic & báo chủ động trong 1 giờ", Toast.LENGTH_SHORT).show()
            setDockVisible(false)
        }, pillParams())
        for ((modeKey, label, desc) in listOf(
            Triple("balanced", "Cân bằng", "Lọc tiếng vọng và cân bằng độ nhạy mic"),
            Triple("native", "Gốc Muse", "Muse Call (lọc vọng DSP, cắt lời tự nhiên)"),
            Triple("strict", "Ngắt bằng giọng", "Nói tiếp để ngắt lời, lọc tiếng động ngắn"),
            Triple("no_barge", "Cấm cắt", "Khóa mic khi ${profile.robot} nói (chạm/bấm Volume để ngắt)"),
        )) {
            micStrip.addView(dockButton(label, 0xFF1B2433.toInt(), 0xFFD4E6FC.toInt()) {
                RobotState.setMicFilterMode(this, modeKey)
                Toast.makeText(this, desc, Toast.LENGTH_SHORT).show()
                setDockVisible(false)
            }, pillParams())
        }
        micStripWrap = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(micStrip)
        }
        overlay.addView(
            micStripWrap,
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) },
        )

        // Both rows fit the Pixel in landscape. The face uses the space left above this panel.
        dockWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = pillBg(0xFF09111F.toInt(), 0xFF253951.toInt(), dp(24))
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }
        fun dockRow() = LinearLayout(this).also {
            it.orientation = LinearLayout.HORIZONTAL
            dockWrap.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        val mainRow = dockRow()
        val extraRow = dockRow()
        fun LinearLayout.tile(button: Button) {
            button.setPadding(dp(4), 0, dp(4), 0)
            button.maxLines = 2
            addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        }
        mainRow.tile(dockButton("Gọi ${profile.robot}", 0xFF86E4F4.toInt(), 0xFF071D2B.toInt()) {
            setDockVisible(false)
            launchCall(video = false)
        })
        mainRow.tile(dockButton("Việc Muse", 0xFF183349.toInt(), 0xFF9CE8FF.toInt()) {
            setDockVisible(false)
            MuseWork.show(this)
        })
        pomoDockBtn = dockButton("Pomodoro", 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            pomoStripVisible = !pomoStripVisible
            pomoStripWrap.visibility = if (pomoStripVisible) View.VISIBLE else View.GONE
            if (pomoStripVisible) {
                moodStripVisible = false; moodStripWrap.visibility = View.GONE
                micStripVisible = false; micStripWrap.visibility = View.GONE
            }
            scheduleDockHide()
        }.apply { setTypeface(null, android.graphics.Typeface.BOLD) }
        mainRow.tile(pomoDockBtn)
        mainRow.tile(dockButton("Muse duyệt", 0xFF30271B.toInt(), 0xFFFFD296.toInt()) {
            setDockVisible(false)
            if (!RobotState.openOfficialMuse(this)) {
                Toast.makeText(this, "Không tìm thấy app Muse from Meta", Toast.LENGTH_SHORT).show()
            }
        })
        mainRow.tile(dockButton("Điều khiển", 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            setDockVisible(false)
            showControls()
        })
        extraRow.tile(dockButton("Video", 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            setDockVisible(false)
            launchCall(video = true)
        })
        extraRow.tile(dockButton("Nhìn cái này", 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            setDockVisible(false)
            startActivity(Intent(this, QuickSnapActivity::class.java))
        })
        extraRow.tile(dockButton("Quay xem", 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            setDockVisible(false)
            startActivity(
                Intent(this, VisionCaptureActivity::class.java).putExtra(
                    "request",
                    JSONObject().put("mode", "watch").put("auto_start", false).toString(),
                ),
            )
        })
        extraRow.tile(dockButton("Trạng thái", 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            moodStripVisible = !moodStripVisible
            moodStripWrap.visibility = if (moodStripVisible) View.VISIBLE else View.GONE
            if (moodStripVisible) {
                pomoStripVisible = false; pomoStripWrap.visibility = View.GONE
                micStripVisible = false; micStripWrap.visibility = View.GONE
            }
            scheduleDockHide()
        })
        micFilterBtn = dockButton(RobotState.micFilterLabel(RobotState.micFilterMode(this)), 0xFF132034.toInt(), 0xFFD4E6FC.toInt()) {
            micStripVisible = !micStripVisible
            micStripWrap.visibility = if (micStripVisible) View.VISIBLE else View.GONE
            if (micStripVisible) {
                moodStripVisible = false; moodStripWrap.visibility = View.GONE
                pomoStripVisible = false; pomoStripWrap.visibility = View.GONE
            }
            scheduleDockHide()
        }
        extraRow.tile(micFilterBtn)
        overlay.addView(dockWrap, LinearLayout.LayoutParams(-1, -2))
        overlay.addOnLayoutChangeListener { box, _, top, _, _, _, _, _, _ ->
            val occupied = dockVisible || bannerBox.visibility == View.VISIBLE
            faceView.contentBottom = if (occupied) top + box.paddingTop else 0
        }

        root.addView(overlay, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
        presenceMonitor = DeskPresenceMonitor(
            this,
            onReturnToDesk = { triggerProactiveCheckin("return") },
            onPeriodicCheckin = { triggerProactiveCheckin("periodic") },
            onDailyBriefing = { kind -> triggerDailyBriefing(kind) },
            onFamilyDetected = { familyName ->
                if (!CallSession.isActive() && !RobotState.approvalPending && !PomodoroTimer.isFocusDnd()) {
                    RobotState.setFace(RobotState.Mood.HAPPY, "Chào $familyName ạ!", ttlMs = 10_000L)
                }
            },
            onStrangerDetected = { jpegBytes, ownerSim, checkInfo -> handleStrangerDetected(jpegBytes, ownerSim, checkInfo) },
        )
        RobotState.updateBattery(this)
        applyImmersive()
        renderState()
    }

    private fun pillBg(fill: Int, stroke: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusPx.toFloat()
        setStroke(dp(1), stroke)
    }

    private fun pillParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(-2, dp(48)).apply {
        marginStart = dp(5)
        marginEnd = dp(5)
    }

    private fun dockButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(fg)
        background = pillBg(bg, Color.TRANSPARENT, dp(14))
        setPadding(dp(14), 0, dp(14), 0)
        minHeight = dp(48)
        minWidth = 0
        setOnClickListener {
            RobotState.touchActivity()
            onClick()
        }
    }

    private fun showControls(filter: String? = null) {
        startActivity(Intent(this, ControlActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("page", if (filter == null) ControlActivity.TAB_ROBOT else ControlActivity.TAB_TASKS)
            if (filter != null) putExtra("taskFilter", filter)
        })
    }

    private fun launchCall(video: Boolean) {
        if (!CallSession.isActive()) DeskReading.stopIfActive()
        if (!video) {
            // Keep the pure-black OLED Robot Face visible throughout the entire voice call!
            if (CallSession.isActive()) {
                renderState()
                return
            }
            if (CallSession.permissionCheck(applicationContext)) {
                CallSession.start(applicationContext, false, proactiveGreeting = false)
                renderState()
            } else {
                startActivity(
                    Intent(this, CallActivity::class.java)
                        .putExtra(CallActivity.EXTRA_AUTO_DIAL, true)
                        .putExtra(CallActivity.EXTRA_AUTO_VIDEO, false),
                )
            }
            return
        }
        startActivity(
            Intent(this, CallActivity::class.java)
                .putExtra(CallActivity.EXTRA_AUTO_DIAL, true)
                .putExtra(CallActivity.EXTRA_AUTO_VIDEO, true),
        )
    }

    @Volatile private var checkinBusy = false

    private fun triggerReturnGreeting() = triggerProactiveCheckin("manual")

    private fun triggerDailyBriefing(kind: String) = prepareUpdate(kind, daily = true)

    private fun triggerProactiveCheckin(reason: String) = prepareUpdate(reason, daily = false)

    private fun prepareUpdate(reason: String, daily: Boolean) {
        if (MuseWork.mode != 0 || checkinBusy || CallSession.isActive() || RobotState.approvalPending || DeskReading.current.active) return
        if (reason != "manual" && (PomodoroTimer.isFocusDnd() || RobotState.isQuietHours())) return
        val currentWork = MuseWork.rows.filter {
            !it.stale && (it.running || it.state == "failed") && System.currentTimeMillis() - it.at in 0..86_400_000L
        }.take(4)
        if (reason in setOf("return", "periodic") && currentWork.isEmpty() &&
            DeskBoardStore.listTasks(this, "open").isEmpty()) return
        checkinBusy = true
        presenceMonitor.noteCheckinSent()
        RobotState.touchActivity()
        brightenNow()
        val label = when (reason) {
            "morning" -> "${profile.robot} đang điểm các việc ưu tiên hôm nay…"
            "evening" -> "${profile.robot} đang tổng hợp việc cuối ngày…"
            "return" -> "Chào ${profile.owner} quay lại bàn. ${profile.robot} đang xem các việc còn mở…"
            else -> "${profile.robot} đang xem các việc cần chú ý…"
        }
        RobotState.setFace(RobotState.Mood.HAPPY, label, ttlMs = 35_000L)
        val appCtx = applicationContext
        Thread({
            val result = try {
                val tasks = currentWork.joinToString("\n", postfix = "\n") { "- Muse [${it.label}] ${it.title.take(100)}" } +
                    DeskBoardStore.listTasks(appCtx, "open")
                    .take(if (daily) 7 else 5)
                    .joinToString("\n") { "- [${it.status}] ${it.title}" }
                Startup.ensurePython(appCtx)
                val fn = if (daily) "daily_briefing" else "proactive_checkin"
                val followUp = DeviceBridge.current?.shouldAutoOpenCall() == true
                JSONObject(Python.getInstance().getModule("androidtv.proactive")
                    .callAttr(fn, reason, tasks, followUp).toString())
            } catch (_: Exception) {
                JSONObject()
            } finally {
                checkinBusy = false
            }
            if (!result.optBoolean("spoken")) main.post {
                if (!isFinishing && !isDestroyed && !DeskReading.current.active &&
                    !RobotState.approvalPending && !CallSession.isActive()) {
                    val text = result.optString("summary").ifBlank { "Chưa đọc được. Anh kiểm tra kết nối Muse nhé." }
                    RobotState.setFace(RobotState.Mood.IDLE, text, 12_000L)
                }
            }
        }, "eddy-desk-update").start()
    }

    @Volatile private var inCallSnapBusy = false

    private fun triggerInCallSnap() {
        if (inCallSnapBusy) return
        inCallSnapBusy = true
        inCallSnapBtn.isEnabled = false
        inCallSnapBtn.text = "Đang chụp…"
        val appCtx = applicationContext
        Thread({
            try {
                val bmp = SilentCameraCapture.captureSilentBitmap(appCtx, useFront = true, timeoutMs = 4500L)
                if (bmp == null) {
                    main.post { Toast.makeText(this, "Không mở được camera trước", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                val jpeg = try {
                    SilentCameraCapture.bitmapToJpeg(bmp, quality = 85, maxEdge = 1280)
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
                Startup.ensurePython(appCtx)
                val raw = Python.getInstance().getModule("androidtv.proactive")
                    .callAttr(
                        "send_vision_image",
                        jpeg,
                        "Đây là vật vừa được đưa trước camera trong lúc gọi. Hãy xem và trả lời trực tiếp nhé!",
                        false,
                        false,
                        "incall_snap.jpg",
                    )
                    .toString()
                val ok = try { JSONObject(raw).optBoolean("ok") } catch (_: Exception) { false }
                main.post {
                    Toast.makeText(
                        this,
                        if (ok) "Đã gửi ảnh cho ${profile.robot} xem ngay trong cuộc gọi!" else "Chưa gửi được ảnh — thử lại nhé",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                inCallSnapBusy = false
                main.post {
                    inCallSnapBtn.isEnabled = true
                    inCallSnapBtn.text = "Chụp xem"
                }
            }
        }, "eddy-incall-snap").start()
    }

    private fun handleStrangerDetected(jpegBytes: ByteArray, ownerSim: Float, checkInfo: String = "") {
        val ts = java.text.SimpleDateFormat("HH:mm dd/MM", java.util.Locale.getDefault()).format(java.util.Date())
        val pct = (ownerSim * 100f).toInt().coerceIn(0, 100)
        FaceIdEngine.noteStrangerAlertSent()
        val detailLine = listOf(
            "Nhận diện cục bộ khớp chủ nhân $pct%",
            checkInfo,
            "đã chụp ảnh cam trước âm thầm gửi Muse.",
        ).filter { it.isNotBlank() }.joinToString(" · ")
        DeskBoardStore.upsertTask(
            context = applicationContext,
            title = "⚠️ Người lạ ngồi vào bàn ($ts)",
            detail = detailLine,
            status = "todo",
            source = "security",
        )
        val appCtx = applicationContext
        Thread({
            try {
                Startup.ensurePython(appCtx)
                Python.getInstance().getModule("androidtv.proactive")
                    .callAttr("send_stranger_alert", jpegBytes, ownerSim.toDouble(), ts, checkInfo)
            } catch (_: Exception) {
            }
        }, "eddy-stranger-alert").start()
    }

    private fun setDockVisible(visible: Boolean) {
        dockVisible = visible
        dockWrap.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            moodStripVisible = false
            moodStripWrap.visibility = View.GONE
            pomoStripVisible = false
            pomoStripWrap.visibility = View.GONE
            micStripVisible = false
            micStripWrap.visibility = View.GONE
        }
        main.removeCallbacks(hideDockRunnable)
        if (visible) scheduleDockHide()
    }

    private fun scheduleDockHide() {
        main.removeCallbacks(hideDockRunnable)
        main.postDelayed(hideDockRunnable, 9000L)
    }

    private fun handleApprovalDecision(approve: Boolean) {
        val card = shownApproval ?: return
        if (approvalBusy || card !== RobotState.approval || card.reviewOnly) return
        approvalBusy = true
        main.removeCallbacks(countdown)
        bannerHeader.text = if (approve) "ĐANG GỬI QUYẾT ĐỊNH…" else "ĐANG TỪ CHỐI…"
        approveNowBtn.isEnabled = false
        denyNowBtn.isEnabled = false
        openMuseBtn.isEnabled = false
        dismissBtn.isEnabled = false
        RobotState.decide(this, card, approve) { ok, message ->
            approvalBusy = false
            approveNowBtn.isEnabled = true
            denyNowBtn.isEnabled = true
            openMuseBtn.isEnabled = true
            dismissBtn.isEnabled = true
            if (!ok) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            if (!isDestroyed) renderState()
        }
    }

    private fun updatePomodoroButtons() {
        val phase = PomodoroTimer.phase
        val active = phase != PomodoroTimer.Phase.IDLE
        pomoDockBtn.text = when (phase) {
            PomodoroTimer.Phase.FOCUS -> "Pomo ${PomodoroTimer.formattedRemaining()}"
            PomodoroTimer.Phase.BREAK -> "Nghỉ ${PomodoroTimer.formattedRemaining()}"
            PomodoroTimer.Phase.PAUSED -> "Dừng ${PomodoroTimer.formattedRemaining()}"
            PomodoroTimer.Phase.IDLE -> "Pomodoro"
        }
        pomoPauseBtn.visibility = if (active) View.VISIBLE else View.GONE
        pomoPauseBtn.text = if (phase == PomodoroTimer.Phase.PAUSED) "Tiếp tục" else "Tạm dừng"
        pomoAddBtn.visibility = if (active) View.VISIBLE else View.GONE
        pomoStopBtn.visibility = if (active) View.VISIBLE else View.GONE
    }

    private fun renderState() {
        updatePomodoroButtons()
        val muted = WakeWord.isMuted()
        micUnmuteBtn.visibility = if (muted) View.VISIBLE else View.GONE
        micFilterBtn.text = if (muted) "Tắt mic ${WakeWord.muteRemainingMinutes()}p" else RobotState.micFilterLabel(RobotState.micFilterMode(this))
        micFilterBtn.setTextColor(if (muted) 0xFFFFD296.toInt() else 0xFFD4E6FC.toInt())
        val live = CallSession.isLive()
        val card = RobotState.approval
        val reading = DeskReading.current.takeIf { it.active && it.mode != "chat" && card == null && !live }
        val canControl = reading != null && reading.state in setOf("playing", "paused")
        val pending = card != null
        val inVoice = live && !CallSession.isVideo && !pending
        val text = when {
            card != null -> card.text + "\n" + card.explanation
            live -> CallSession.transcript.trim().substringAfterLast('\n').ifBlank {
                when (CallSession.state) {
                    "connecting" -> "Đang nối giọng với ${profile.robot}…"
                    "thinking" -> "${profile.robot} đang nghĩ…"
                    "speaking" -> "${profile.robot} đang trả lời…"
                    else -> "${profile.robot} đang lắng nghe…"
                }
            }
            reading != null -> reading.title
            else -> RobotState.subtitle
        }
        if (dockVisible && (live || pending || reading != null)) setDockVisible(false)
        val changedCard = card !== shownApproval
        shownApproval = card
        shownReadingId = reading?.id.orEmpty()
        if (changedCard) {
            main.removeCallbacks(countdown)
            if (pending) setDockVisible(false)
        }
        bannerBox.visibility = if (text.isNotBlank()) View.VISIBLE else View.GONE
        if (text.isEmpty()) return

        val color = when {
            pending -> 0xFFFBBF24.toInt()
            reading != null || live -> 0xFF38BDF8.toInt()
            else -> 0xFF2C3140.toInt()
        }
        if (bannerBox.tag != color) {
            bannerBox.tag = color
            bannerBox.background = pillBg(if (pending) 0xF2241905.toInt() else 0xF00E1724.toInt(), color, dp(18))
        }
        bannerText.maxLines = if (pending) Int.MAX_VALUE else 4
        bannerText.ellipsize = if (pending) null else TextUtils.TruncateAt.END
        if (changedCard || bannerText.text != text) {
            bannerText.text = text
            bannerScroll.scrollTo(0, 0)
        }
        bannerHeader.visibility = if (pending || reading != null) View.VISIBLE else View.GONE
        bannerHeader.setTextColor(color)
        if (card != null && !approvalBusy) {
            when {
                card.reviewOnly -> bannerHeader.text = "MỞ MUSE ĐỂ KIỂM TRA VÀ XÁC NHẬN"
                card.pcId.isNotBlank() -> {
                    main.removeCallbacks(countdown)
                    countdown.run()
                }
                else -> bannerHeader.text = "MUSE  ·  DUYỆT TẠI CHỖ"
            }
            approveNowBtn.text = "✓ Duyệt một lần"
            denyNowBtn.text = "✕ Từ chối"
        } else if (reading != null) {
            bannerHeader.text = "TỪ MÁY TÍNH  ·  " + reading.label().uppercase()
        }
        fun View.show(visible: Boolean) {
            visibility = if (visible) View.VISIBLE else View.GONE
        }
        approveNowBtn.show(card != null && !card.reviewOnly)
        denyNowBtn.show(card != null && !card.reviewOnly)
        voiceDecisionBtn.show(card != null && !card.reviewOnly && !live && !approvalBusy)
        openMuseBtn.show(card != null && card.pcId.isEmpty())
        pauseReadingBtn.show(canControl)
        pauseReadingBtn.text = if (reading?.state == "paused") "Đọc tiếp" else "Tạm dừng"
        replayReadingBtn.show(canControl)
        replyCallBtn.show(!live && !pending && (canControl || (reading == null && RobotState.mood == RobotState.Mood.SPEAKING)))
        replyCallBtn.text = if (canControl) "Hỏi ${profile.robot}" else "Trả lời ${profile.robot}"
        inCallSnapBtn.show(inVoice)
        bargeInBtn.show(inVoice && CallSession.state in setOf("speaking", "thinking"))
        hangUpBtn.show(live)
        dismissBtn.show(!live || pending)
        dismissBtn.text = if (reading != null) "Dừng đọc" else if (pending) "Bỏ qua" else "Đóng"
        brightenNow()
    }

    private fun activeBrightnessForRoom(): Float {
        val base = when {
            RobotState.isQuietHours() || ambientLux < 5f -> 0.14f
            ambientLux < 30f -> 0.28f
            ambientLux < 250f -> 0.50f
            else -> 0.74f
        }
        return applyThermalCap(base)
    }

    private fun idleBrightnessForRoom(): Float {
        val base = when {
            RobotState.isQuietHours() || ambientLux < 5f -> 0.03f
            ambientLux < 30f -> 0.07f
            ambientLux < 250f -> 0.12f
            else -> 0.18f
        }
        return applyThermalCap(base)
    }

    private fun applyThermalCap(level: Float): Float = when {
        RobotState.batteryTempC >= 41.5f -> minOf(level, 0.04f)
        RobotState.thermalCoolDown -> minOf(level, 0.08f)
        else -> level
    }

    private fun brightenNow() {
        if (RobotState.mood == RobotState.Mood.SLEEP && !CallSession.isLive()) {
            RobotState.setFace(RobotState.Mood.IDLE, "")
        }
        setWindowBrightness(activeBrightnessForRoom())
    }

    private fun updateBrightness() {
        RobotState.updateBattery(this)
        val idleMs = SystemClock.elapsedRealtime() - RobotState.lastInteractionMs
        val target = when {
            RobotState.approvalPending || CallSession.isLive() -> applyThermalCap(maxOf(activeBrightnessForRoom(), 0.35f))
            presenceMonitor.away && idleMs > 90_000L -> applyThermalCap(0.03f)
            PomodoroTimer.isActive() -> applyThermalCap(maxOf(idleBrightnessForRoom(), if (RobotState.isQuietHours() || ambientLux < 5f) 0.10f else 0.18f))
            (RobotState.isQuietHours() && idleMs > 60_000L) || idleMs > 600_000L -> {
                if (RobotState.mood == RobotState.Mood.IDLE) {
                    RobotState.setFace(RobotState.Mood.SLEEP, "")
                }
                applyThermalCap(if (ambientLux < 5f || RobotState.isQuietHours()) 0.03f else 0.06f)
            }
            idleMs > 90_000L -> idleBrightnessForRoom()
            else -> activeBrightnessForRoom()
        }
        setWindowBrightness(target)
    }

    private fun setWindowBrightness(level: Float) {
        if (kotlin.math.abs(currentBrightness - level) < 0.02f) return
        currentBrightness = level
        val lp = window.attributes
        lp.screenBrightness = level
        window.attributes = lp
    }

    @Suppress("DEPRECATION")
    private fun applyImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        WakeWord.userActed(this, event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        if (CallSession.isLive() && !CallSession.isVideo && CallSession.state == "speaking") {
                            swallowVolUp = true
                            RobotState.touchActivity()
                            brightenNow()
                            CallSession.bargeIn()
                            return true
                        }
                        if (!CallSession.isActive() && !DeskReading.current.active && !MuseWork.readingLink && !RobotState.approvalPending) {
                            swallowVolUp = true
                            RobotState.touchActivity()
                            brightenNow()
                            setDockVisible(false)
                            launchCall(video = false)
                            return true
                        }
                    }
                    if (swallowVolUp) return true
                } else if (event.action == KeyEvent.ACTION_UP && swallowVolUp) {
                    swallowVolUp = false
                    return true
                }
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (CallSession.isLive() && !CallSession.isVideo) {
                        if (event.repeatCount == 0 && CallSession.state == "speaking") {
                            swallowVolDown = true
                            RobotState.touchActivity()
                            brightenNow()
                            CallSession.bargeIn()
                            return true
                        }
                        if (event.repeatCount == 6) {
                            swallowVolDown = true
                            RobotState.touchActivity()
                            CallSession.hangUp()
                            return true
                        }
                    } else if ((DeskReading.current.active || MuseWork.readingLink) && event.repeatCount == 6) {
                        swallowVolDown = true
                        RobotState.touchActivity()
                        if (DeskReading.current.active) DeskReading.stopIfActive()
                        else MuseWork.queuedIds.firstOrNull()?.let { MuseWork.linkControl(it, "skip_audio") }
                        return true
                    }
                    if (swallowVolDown) return true
                } else if (event.action == KeyEvent.ACTION_UP && swallowVolDown) {
                    swallowVolDown = false
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        WakeWord.userActed(this, event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            presenceMonitor.markPresent(triggerGreetingIfReturned = false)
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        if (profile != DeskProfile.read(this)) {
            recreate()
            return
        }
        RobotState.observe(observer)
        DeskBoardStore.observe(boardObserver)
        CallSession.observe(observer)
        WakeWord.observe(observer)
        PomodoroTimer.observe(observer)
        faceView.refreshBriefNow()
        proximitySensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        lightSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        presenceMonitor.start()
        if (GadgetService.lastState in listOf("stopped", "error")) {
            GadgetService.start(this)
        }
        main.removeCallbacks(dimmer)
        main.post(dimmer)
        renderState()
    }

    private var voiceDecision: ApprovalVoiceDialog? = null

    private fun askByVoice(card: RobotState.Approval) {
        voiceDecision?.close()
        voiceDecision = ApprovalVoiceDialog(this, card).also { it.show() }
    }

    override fun onPause() {
        voiceDecision?.close()
        voiceDecision = null
        super.onPause()
    }

    override fun onStop() {
        presenceMonitor.stop()
        RobotState.unobserve(observer)
        DeskBoardStore.unobserve(boardObserver)
        CallSession.unobserve(observer)
        WakeWord.unobserve(observer)
        PomodoroTimer.unobserve(observer)
        sensorManager?.unregisterListener(this)
        main.removeCallbacks(dimmer)
        main.removeCallbacks(countdown)
        setDockVisible(false)
        super.onStop()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_LIGHT) {
            val lux = event.values.firstOrNull() ?: return
            ambientLux = ambientLux * 0.7f + lux * 0.3f
            return
        }
        if (event.sensor.type != Sensor.TYPE_PROXIMITY) return
        val dist = event.values.firstOrNull() ?: return
        val maxRange = event.sensor.maximumRange.coerceAtLeast(1f)
        val near = dist < minOf(3.0f, maxRange * 0.6f)
        val edge = near && !wasNear
        wasNear = near
        val now = SystemClock.elapsedRealtime()
        if (edge && now - lastWaveMs > 4000L) {
            lastWaveMs = now
            RobotState.touchActivity()
            brightenNow()
            if (CallSession.isLive()) {
                if (!CallSession.isVideo && CallSession.state == "speaking") {
                    CallSession.bargeIn()
                }
                return
            }
            if (RobotState.approvalPending || DeskReading.current.active) {
                setDockVisible(false)
                return
            }
            val greeted = presenceMonitor.markPresent(triggerGreetingIfReturned = true)
            if (!greeted && RobotState.proactiveAutoCallEnabled(this) && !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) {
                setDockVisible(false)
                RobotState.setFace(RobotState.Mood.LISTENING, "Đã nhận vẫy tay — đang nối giọng ${profile.robot}…", ttlMs = 6000L)
                launchCall(video = false)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
