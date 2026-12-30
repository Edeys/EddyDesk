package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import ai.muse.gadgeteverywhere.Ui.dp
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Landscape on-device face enrollment & live verification UI for Pixel 4 Desk Robot.
 * Uses ML Kit Face Detection + InsightFace w600k_mbf.onnx (local face matching).
 */
@Suppress("DEPRECATION")
class FaceEnrollActivity : Activity(), TextureView.SurfaceTextureListener {
    private val ownerName by lazy { DeskProfile.read(this).owner }
    private lateinit var preview: TextureView
    private lateinit var guideText: TextView
    private lateinit var resultBadge: TextView
    private lateinit var nameInput: EditText
    private lateinit var ownerChip: Button
    private lateinit var familyChip: Button
    private lateinit var enrollBtn: Button
    private lateinit var testBtn: Button
    private lateinit var alertToggleBtn: Button
    private lateinit var scheduleNote: TextView
    private lateinit var profilesBox: LinearLayout

    private val camThread = HandlerThread("muse-face-enroll")
    private lateinit var camHandler: Handler
    private val mlExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "muse-face-ml").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var surface: Surface? = null
    private var previewSize: Size? = null
    private var sensorOrientation = 270
    private val latestFrame = AtomicReference<Bitmap?>(null)
    @Volatile private var active = false
    @Volatile private var busy = false
    private var selectedRole = "owner"
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        camThread.start()
        camHandler = Handler(camThread.looper)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF0A0D12.toInt())
        }

        // Left: Live front-camera preview + live guidance overlay
        val leftFrame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = TextureView(this).apply { surfaceTextureListener = this@FaceEnrollActivity }
        leftFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))

        guideText = TextView(this).apply {
            text = "Ngồi tự nhiên trước điện thoại — bấm 'Chụp 5 mẫu tự động'"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = pillBg(0xCC090D16.toInt(), 0xFF38BDF8.toInt(), 14)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        leftFrame.addView(
            guideText,
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                setMargins(dp(16), dp(12), dp(16), dp(14))
            },
        )
        root.addView(leftFrame, LinearLayout.LayoutParams(0, -1, 1.25f))

        // Right: Enrollment & verification controls
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val hdrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        hdrRow.addView(
            TextView(this).apply {
                text = "Nhận diện khuôn mặt"
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xFF38BDF8.toInt())
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        hdrRow.addView(
            miniBtn("Đóng", 0xFF262932.toInt(), 0xFFE2E8F0.toInt()) { finish() },
            LinearLayout.LayoutParams(-2, dp(36)),
        )
        panel.addView(hdrRow)

        resultBadge = TextView(this).apply {
            text = "100% offline (ArcFace w600k_mbf) — ảnh không gửi ra ngoài"
            textSize = 12f
            setTextColor(0xFFCBD5E1.toInt())
            background = pillBg(0xFF141923.toInt(), 0xFF273043.toInt(), 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        }
        panel.addView(resultBadge)

        val roleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        ownerChip = miniBtn("Chủ thiết bị", 0xFF0C2A44.toInt(), 0xFF38BDF8.toInt()) { selectRole("owner") }
        familyChip = miniBtn("Người thân", 0xFF1A202C.toInt(), 0xFFCBD5E1.toInt()) { selectRole("family") }
        roleRow.addView(ownerChip, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        roleRow.addView(familyChip, LinearLayout.LayoutParams(0, dp(38), 1f))
        panel.addView(roleRow)

        nameInput = Ui.field(this, "Tên người đăng ký (vd. Minh, Mai)").apply {
            setText(ownerName)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        panel.addView(nameInput)

        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        enrollBtn = miniBtn("Chụp 5 mẫu tự động", 0xFF22C55E.toInt(), 0xFF052E16.toInt(), bold = true) {
            startAutoEnroll()
        }
        testBtn = miniBtn("Thử nhận diện", 0xFF38BDF8.toInt(), 0xFF041422.toInt(), bold = true) {
            runLiveTest()
        }
        actRow.addView(enrollBtn, LinearLayout.LayoutParams(0, dp(42), 1.3f).apply { marginEnd = dp(6) })
        actRow.addView(testBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        panel.addView(actRow)

        alertToggleBtn = miniBtn("", 0xFF1E293B.toInt(), 0xFFFDE68A.toInt(), bold = true) {
            toggleStrangerAlert(this) { refreshUi() }
        }
        panel.addView(alertToggleBtn, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(6) })

        scheduleNote = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF93C5FD.toInt())
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        panel.addView(scheduleNote)

        panel.addView(TextView(this).apply {
            text = "Khuôn mặt đã lưu trên điện thoại:"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 0, 0, dp(6))
        })

        profilesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(profilesBox)

        val scroll = ScrollView(this).apply { addView(panel) }
        root.addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
        setContentView(root)

        selectRole("owner")
        refreshUi()
    }

    private fun selectRole(role: String) {
        selectedRole = role
        val isOwner = role == "owner"
        ownerChip.background = pillBg(if (isOwner) 0xFF0C2A44.toInt() else 0xFF1A202C.toInt(), if (isOwner) 0xFF38BDF8.toInt() else 0xFF2D3748.toInt(), 10)
        ownerChip.setTextColor(if (isOwner) 0xFF38BDF8.toInt() else 0xFF94A3B8.toInt())
        familyChip.background = pillBg(if (!isOwner) 0xFF132A1C.toInt() else 0xFF1A202C.toInt(), if (!isOwner) 0xFF4ADE80.toInt() else 0xFF2D3748.toInt(), 10)
        familyChip.setTextColor(if (!isOwner) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
        val cur = nameInput.text.toString().trim()
        if (isOwner && (cur.isEmpty() || cur == "Mẹ" || cur == "Người thân")) {
            nameInput.setText(ownerName)
        } else if (!isOwner && (cur.isEmpty() || cur == ownerName)) {
            nameInput.setText("Mẹ")
        }
    }

    private fun refreshUi() {
        val alertOn = FaceIdEngine.isStrangerAlertEnabled(this)
        alertToggleBtn.text = if (alertOn) "Cảnh báo người lạ (chụp âm thầm): BẬT" else "Cảnh báo người lạ: TẮT"
        alertToggleBtn.background = pillBg(
            if (alertOn) 0xFF2B1C06.toInt() else 0xFF1A202C.toInt(),
            if (alertOn) 0xFFFBBF24.toInt() else 0xFF334155.toInt(),
            10,
        )
        alertToggleBtn.setTextColor(if (alertOn) 0xFFFDE68A.toInt() else 0xFF94A3B8.toInt())
        scheduleNote.text = SecuritySchedule.summaryText(this) + " (tối đa 3 lần/ngày: Sáng · Chiều · Tối)"

        profilesBox.removeAllViews()
        val list = FaceIdEngine.listProfiles(this)
        if (list.isEmpty()) {
            profilesBox.addView(TextView(this).apply {
                text = "Chưa có khuôn mặt nào. Hãy lưu mặt chủ thiết bị trước để bật tính năng phân biệt chủ nhân & người lạ."
                textSize = 12f
                setTextColor(0xFF64748B.toInt())
            })
            return
        }
        for (p in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg(0xFF141821.toInt(), if (p.role == "owner") 0xFF38BDF8.toInt() else 0xFF4ADE80.toInt(), 10)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
            }
            val roleVi = if (p.role == "owner") "Chủ nhân" else "Người thân"
            val adapt = if (p.adaptiveEmbeddings.isNotEmpty()) " + ${p.adaptiveEmbeddings.size} tự học" else ""
            row.addView(
                TextView(this).apply {
                    text = "${p.name} ($roleVi · ${p.embeddings.size} mẫu$adapt)"
                    textSize = 13f
                    setTextColor(0xFFF1F5F9.toInt())
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            row.addView(
                miniBtn("Xóa", 0xFF3B1519.toInt(), 0xFFFCA5A5.toInt()) {
                    FaceIdEngine.deleteProfile(this, p.id)
                    refreshUi()
                },
                LinearLayout.LayoutParams(-2, dp(32)),
            )
            profilesBox.addView(row)
        }
    }

    private fun startAutoEnroll() {
        if (busy) return
        val name = nameInput.text.toString().trim().ifBlank {
            if (selectedRole == "owner") ownerName else "Người thân"
        }
        val role = selectedRole
        busy = true
        enrollBtn.isEnabled = false
        testBtn.isEnabled = false

        val prompts = listOf(
            "Mẫu 1/5: Nhìn thẳng vào camera…",
            "Mẫu 2/5: Hơi xoay mặt sang trái một chút…",
            "Mẫu 3/5: Hơi xoay mặt sang phải một chút…",
            "Mẫu 4/5: Hơi ngẩng/cúi nhẹ tự nhiên…",
            "Mẫu 5/5: Giữ tư thế ngồi làm việc bình thường…",
        )
        mlExecutor.execute {
            var okCount = 0
            try {
                for (i in prompts.indices) {
                    if (!active) break
                    main.post { guideText.text = prompts[i] }
                    Thread.sleep(if (i == 0) 650L else 1050L)
                    // Retry up to 3 frames within 700ms if a frame was blurry/missed
                    var captured = false
                    for (attempt in 0 until 3) {
                        val snap = grabLatestCopy()
                        if (snap != null) {
                            try {
                                val res = FaceIdEngine.enrollBitmap(applicationContext, snap, name, role, replaceExisting = false)
                                if (res.optBoolean("ok")) {
                                    okCount++
                                    captured = true
                                    val total = res.optInt("samples")
                                    main.post {
                                        resultBadge.text = "Đã lưu mẫu ${i + 1}/5 cho $name (tổng $total mẫu)"
                                        resultBadge.setTextColor(0xFF4ADE80.toInt())
                                    }
                                    break
                                }
                            } finally {
                                snap.recycle()
                            }
                        }
                        Thread.sleep(260L)
                    }
                    if (!captured) {
                        main.post { guideText.text = "Chưa rõ mặt ở mẫu ${i + 1}/5 — đang thử mẫu tiếp…" }
                    }
                }
            } finally {
                busy = false
                main.post {
                    enrollBtn.isEnabled = true
                    testBtn.isEnabled = true
                    refreshUi()
                    if (okCount > 0) {
                        guideText.text = "Hoàn tất! Đã lưu $okCount mẫu khuôn mặt cho $name — bấm 'Thử nhận diện' để kiểm tra!"
                        resultBadge.text = "✓ Đã lưu $okCount mẫu cho $name (có thể bấm thêm lần nữa khi đeo/bỏ kính hoặc buổi tối)"
                        resultBadge.setTextColor(0xFF4ADE80.toInt())
                    } else {
                        guideText.text = "Không bắt được khuôn mặt rõ — ngồi gần hơn hoặc tăng sáng rồi thử lại nhé"
                        resultBadge.text = "Chưa lưu được mẫu — kiểm tra ánh sáng và góc mặt"
                        resultBadge.setTextColor(0xFFFCA5A5.toInt())
                    }
                }
            }
        }
    }

    private fun runLiveTest() {
        if (busy) return
        busy = true
        testBtn.isEnabled = false
        guideText.text = "Đang nhận diện khuôn mặt…"
        mlExecutor.execute {
            try {
                val snap = grabLatestCopy()
                if (snap == null) {
                    main.post {
                        resultBadge.text = "Chưa có khung hình từ camera"
                        resultBadge.setTextColor(0xFFFCA5A5.toInt())
                    }
                    return@execute
                }
                val res = try {
                    FaceIdEngine.identify(applicationContext, snap)
                } finally {
                    snap.recycle()
                }
                val pct = (res.similarity * 100f).toInt().coerceIn(0, 100)
                val ownerPct = (res.bestOwnerSim * 100f).toInt().coerceIn(0, 100)
                val qTag = if (res.qualityNote.isNotBlank()) " · ${res.qualityNote}" else ""
                val (msg, color) = when (res.role) {
                    "owner" -> "✓ ĐÚNG CHỦ NHÂN: ${res.name} (khớp $pct%$qTag)" to 0xFF4ADE80.toInt()
                    "family" -> "✓ NGƯỜI THÂN: ${res.name} (khớp $pct%$qTag)" to 0xFF38BDF8.toInt()
                    "stranger" -> "⚠️ NGƯỜI LẠ! (khớp chủ nhân chỉ $ownerPct%$qTag — sẽ chụp âm thầm gửi Muse)" to 0xFFF87171.toInt()
                    "uncertain" -> "Chưa chắc chắn ($pct%$qTag — không báo nhầm)" to 0xFFFBBF24.toInt()
                    "unenrolled" -> "Đã thấy mặt (${res.faceCount}) — hãy lưu mặt chủ thiết bị trước!" to 0xFFFBBF24.toInt()
                    else -> "Không thấy khuôn mặt rõ trong khung hình" to 0xFF94A3B8.toInt()
                }
                main.post {
                    resultBadge.text = msg
                    resultBadge.setTextColor(color)
                    guideText.text = msg
                }
            } finally {
                busy = false
                main.post { testBtn.isEnabled = true }
            }
        }
    }

    private fun grabLatestCopy(): Bitmap? {
        val cur = latestFrame.get() ?: return null
        return try {
            if (cur.isRecycled) null else cur.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!active || camera != null || !preview.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        val gen = ++generation
        try {
            val manager = getSystemService(CameraManager::class.java)
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            } ?: manager.cameraIdList.firstOrNull() ?: return
            val info = manager.getCameraCharacteristics(id)
            sensorOrientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val map = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))

            val yuvSize = map.getOutputSizes(ImageFormat.YUV_420_888)
                .filter { it.width in 960..1280 && it.height in 720..960 }
                .minByOrNull { it.width * it.height }
                ?: map.getOutputSizes(ImageFormat.YUV_420_888)
                    .filter { it.width in 640..960 && it.height in 480..720 }
                    .maxByOrNull { it.width * it.height }
                ?: Size(640, 480)

            var lastDecodeMs = 0L
            reader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ src ->
                    val img = try { src.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastDecodeMs >= 260L && active && gen == generation) {
                            lastDecodeMs = now
                            val rot = SilentCameraCapture.uprightRotationDegrees(this@FaceEnrollActivity, sensorOrientation, true)
                            val bmp = SilentCameraCapture.yuvToBitmap(img, rot, jpegQuality = 85)
                            if (bmp != null) {
                                val old = latestFrame.getAndSet(bmp)
                                if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                            }
                        }
                    } finally {
                        img.close()
                    }
                }, camHandler)
            }

            previewSize = map.getOutputSizes(SurfaceTexture::class.java)
                .filter { it.width <= 1280 }
                .maxByOrNull { it.width * it.height }
            previewSize?.let {
                preview.surfaceTexture?.setDefaultBufferSize(it.width, it.height)
                configureTransform(preview.width, preview.height, it)
            }

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!active || gen != generation || !preview.isAvailable) { device.close(); return }
                    camera = device
                    surface = Surface(preview.surfaceTexture)
                    device.createCaptureSession(
                        listOf(requireNotNull(surface), requireNotNull(reader).surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (!active || gen != generation || camera == null) { s.close(); return }
                                session = s
                                try {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(requireNotNull(surface))
                                        addTarget(requireNotNull(reader).surface)
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                                    }
                                    s.setRepeatingRequest(req.build(), null, camHandler)
                                } catch (_: Exception) {
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {}
                        },
                        main,
                    )
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); if (gen == generation) camera = null }
                override fun onError(device: CameraDevice, error: Int) { device.close(); if (gen == generation) camera = null }
            }, main)
        } catch (_: Exception) {
            guideText.text = "Không mở được camera trước"
        }
    }

    private fun closeCamera() {
        generation++
        session?.close(); session = null
        camera?.close(); camera = null
        reader?.close(); reader = null
        surface?.release(); surface = null
        latestFrame.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int, size: Size) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = windowManager.defaultDisplay.rotation
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, size.height.toFloat(), size.width.toFloat())
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewHeight.toFloat() / size.height, viewWidth.toFloat() / size.width)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate(90f * (rotation - 2), cx, cy)
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, cx, cy)
        }
        preview.setTransform(matrix)
    }

    private fun pillBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun miniBtn(label: String, bg: Int, fg: Int, bold: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        if (bold) setTypeface(null, Typeface.BOLD)
        setTextColor(fg)
        background = pillBg(bg, Color.TRANSPARENT, 10)
        setPadding(dp(10), 0, dp(10), 0)
        minHeight = dp(34)
        minWidth = 0
        setOnClickListener { onClick() }
    }

    override fun onResume() { super.onResume(); active = true; openCamera() }
    override fun onStop() { active = false; closeCamera(); super.onStop() }
    override fun onDestroy() {
        camThread.quitSafely()
        mlExecutor.shutdownNow()
        super.onDestroy()
    }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { openCamera() }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {
        previewSize?.let { configureTransform(w, h, it) }
    }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { closeCamera(); return true }
}

internal fun toggleStrangerAlert(host: Activity, refresh: () -> Unit) {
    if (FaceIdEngine.isStrangerAlertEnabled(host)) {
        FaceIdEngine.setStrangerAlertEnabled(host, false)
        refresh()
    } else if (!FaceIdEngine.modelAvailable(host) || !FaceIdEngine.hasOwnerEnrolled(host)) {
        Toast.makeText(host, "Hãy nạp mô hình và lưu khuôn mặt chủ thiết bị trước.", Toast.LENGTH_LONG).show()
    } else {
        android.app.AlertDialog.Builder(host).setTitle("Bật cảnh báo người lạ?")
            .setMessage("Khi mở mặt robot, camera trước sẽ tự kiểm tra tối đa 3 lần mỗi ngày. Ảnh người bị nhận diện là người lạ có thể được gửi đến tài khoản Muse của bạn. Kết quả có thể sai. Chỉ bật khi mọi người đã đồng ý.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Bật cảnh báo") { _, _ ->
                FaceIdEngine.setStrangerAlertEnabled(host, true)
                refresh()
            }.show()
    }
}
