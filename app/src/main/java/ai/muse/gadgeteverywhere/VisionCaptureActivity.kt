package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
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
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.chaquo.python.Python
import org.json.JSONObject
import ai.muse.gadgeteverywhere.Ui.dp
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optimal Vision Capture screen for Pixel 4 Desk Robot — supports two complementary modes:
 * 1) `watch` (Storyboard Multi-Frame Burst, default): captures 2..6 timestamped frames over 2..10s,
 *    stitches a crisp 2x2 or 3x2 labeled storyboard JPEG, and sends via `send_image(output_modality="voice")`
 *    so Eddy understands motion / 360-degree rotation / actions and replies aloud in Eddy's real voice (~4s).
 * 2) `video` (Real MP4 + Audio + Storyboard): records a compact 720p H.264/AAC MP4 clip (<= 7 MiB),
 *    uploads the full MP4 to Muse VM (`gadget-data/video_*.mp4`), AND sends a 2x2 keyframe storyboard
 *    immediately via `send_image(output_modality="voice")` so Eddy gets instant vision + full MP4+audio!
 */
@Suppress("DEPRECATION")
class VisionCaptureActivity : Activity(), TextureView.SurfaceTextureListener {
    private lateinit var preview: TextureView
    private lateinit var badgeView: TextView
    private lateinit var statusView: TextView
    private lateinit var modeBtn: Button
    private lateinit var flipBtn: Button
    private lateinit var actionBtn: Button
    private lateinit var cancelBtn: Button

    private val camThread = HandlerThread("muse-vision-cap")
    private lateinit var camHandler: Handler
    private val main = Handler(Looper.getMainLooper())
    private val uploadExec = Executors.newSingleThreadExecutor { r -> Thread(r, "muse-vision-send").apply { isDaemon = true } }

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var videoFile: File? = null
    private var previewSize: Size? = null

    private var mode = "watch" // "watch" or "video"
    private var useFront = true
    private var targetFrames = 4
    private var durationMs = 4500L
    private var withAudio = true
    private var speakReply = true
    private var openCallAfter = false
    private var promptText = ""
    private var sensorOrientation = 270
    private var autoStart = true

    @Volatile private var active = false
    @Volatile private var capturing = false
    @Volatile private var sending = false
    @Volatile private var generation = 0

    // Watch-mode frame collection
    private val collected = mutableListOf<Pair<Float, Bitmap>>()
    private var captureStartMs = 0L
    private var nextSampleElapsedMs = 0L
    private var sampleStepMs = 1300L
    private val finishVideoRunnable = Runnable { if (capturing && mode == "video") finishVideoCapture() }
    private val timerTick = object : Runnable {
        override fun run() {
            if (!capturing) return
            val elapsed = SystemClock.elapsedRealtime() - captureStartMs
            val sec = elapsed / 1000.0
            val totalSec = durationMs / 1000.0
            if (mode == "video") {
                badgeView.text = String.format(Locale.US, "● REC  %.1fs / %.0fs", sec, totalSec)
            } else {
                val count = synchronized(collected) { collected.size }
                badgeView.text = String.format(Locale.US, "● QUAN SÁT  %d/%d khung  (%.1fs)", count, targetFrames, sec)
            }
            main.postDelayed(this, 180L)
        }
    }

    companion object {
        private const val TAG = "VisionCapture"
        private const val DEFAULT_WATCH_PROMPT =
            "Mình vừa quay chuỗi khung hình liên tiếp trước camera bàn làm việc. Hãy xem kỹ các mốc thời gian (0s -> cuối), nhận xét chuyển động/vật thể/tình huống và trả lời ngắn gọn, tự nhiên bằng tiếng Việt nhé."
        private const val DEFAULT_VIDEO_PROMPT =
            "Mình vừa quay 1 đoạn video ngắn từ camera điện thoại. Ảnh đính kèm là 4 khung hình mốc thời gian của clip, còn file video MP4 đầy đủ (kèm âm thanh) đã tải lên thư mục VM. Hãy xem và trả lời bằng tiếng Việt nhé."

        fun stitchStoryboard(frames: List<Pair<Float, Bitmap>>, headerText: String): ByteArray {
            require(frames.isNotEmpty()) { "no frames" }
            val count = frames.size
            val cols = when {
                count <= 1 -> 1
                count <= 4 -> 2
                else -> 3
            }
            val rows = (count + cols - 1) / cols
            val cellW = if (cols == 3) 480 else 640
            val cellH = if (cols == 3) 360 else 440
            val headerH = 44
            val gap = 6
            val outW = cols * cellW + (cols + 1) * gap
            val outH = headerH + rows * cellH + (rows + 1) * gap

            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(0xFF0A0D12.toInt())

            val hdrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFE2E8F0.toInt()
                textSize = 22f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText(headerText, gap + 8f, 30f, hdrPaint)

            val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC000000.toInt() }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF38BDF8.toInt()
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }
            val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF38BDF8.toInt()
                textSize = 24f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }

            frames.forEachIndexed { idx, (sec, bmp) ->
                val col = idx % cols
                val row = idx / cols
                val left = gap + col * (cellW + gap)
                val top = headerH + gap + row * (cellH + gap)
                val dst = RectF(left.toFloat(), top.toFloat(), (left + cellW).toFloat(), (top + cellH).toFloat())

                // Center-crop source bitmap to cell aspect ratio so nothing stretches
                val srcAspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()
                val dstAspect = cellW.toFloat() / cellH.toFloat()
                val srcRect = if (srcAspect > dstAspect) {
                    val cropW = (bmp.height * dstAspect).toInt().coerceAtMost(bmp.width)
                    val xOff = (bmp.width - cropW) / 2
                    Rect(xOff, 0, xOff + cropW, bmp.height)
                } else {
                    val cropH = (bmp.width / dstAspect).toInt().coerceAtMost(bmp.height)
                    val yOff = (bmp.height - cropH) / 2
                    Rect(0, yOff, bmp.width, yOff + cropH)
                }
                canvas.drawBitmap(bmp, srcRect, dst, imgPaint)
                canvas.drawRect(dst, borderPaint)

                val tag = String.format(Locale.US, "#%d · %.1fs", idx + 1, sec)
                val tw = tagPaint.measureText(tag)
                val pill = RectF(left + 8f, top + 8f, left + 26f + tw, top + 42f)
                canvas.drawRoundRect(pill, 8f, 8f, pillPaint)
                canvas.drawText(tag, left + 17f, top + 33f, tagPaint)
            }

            val baos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 83, baos)
            out.recycle()
            return baos.toByteArray()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        intent.getStringExtra("request")?.let { raw ->
            try {
                val req = JSONObject(raw)
                mode = req.optString("mode", "watch").lowercase(Locale.ROOT).let {
                    if (it == "video") "video" else "watch"
                }
                useFront = req.optString("lens", "front").lowercase(Locale.ROOT) != "back"
                targetFrames = req.optInt("frames", 4).coerceIn(2, 6)
                val defDur = if (mode == "video") 6.0 else 4.5
                durationMs = (req.optDouble("duration_s", defDur).coerceIn(2.0, 12.0) * 1000.0).toLong()
                withAudio = req.optBoolean("with_audio", true)
                speakReply = req.optBoolean("speak", true)
                openCallAfter = req.optBoolean("open_call", false)
                promptText = req.optString("prompt", "").trim()
                autoStart = req.optBoolean("auto_start", true)
            } catch (_: Exception) {
            }
        }
        if (promptText.isEmpty()) {
            promptText = if (mode == "video") DEFAULT_VIDEO_PROMPT else DEFAULT_WATCH_PROMPT
        }

        camThread.start()
        camHandler = Handler(camThread.looper)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = TextureView(this).apply { surfaceTextureListener = this@VisionCaptureActivity }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))

        badgeView = TextView(this).apply {
            text = if (mode == "video") "VIDEO MP4 · SẴN SÀNG" else "QUAN SÁT ĐA KHUNG · SẴN SÀNG"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                setColor(0xCC991B1B.toInt())
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        root.addView(
            badgeView,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(18), dp(16), dp(18), dp(12))
            },
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xCC0A0C10.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        statusView = TextView(this).apply {
            text = if (mode == "video") "Đang mở camera quay video MP4 gửi Eddy…" else "Xoay vật thể / thao tác trước camera — đang chuẩn bị…"
            textSize = 15f
            setTextColor(0xFFF2F3F5.toInt())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        modeBtn = Ui.secondaryButton(this, modeLabel()).apply {
            setOnClickListener {
                if (sending) return@setOnClickListener
                stopActiveCapture(discard = true)
                mode = if (mode == "watch") "video" else "watch"
                if (promptText == DEFAULT_WATCH_PROMPT || promptText == DEFAULT_VIDEO_PROMPT) {
                    promptText = if (mode == "video") DEFAULT_VIDEO_PROMPT else DEFAULT_WATCH_PROMPT
                }
                durationMs = if (mode == "video") 6000L else 4500L
                text = modeLabel()
                autoStart = false
                closeCamera()
                openCamera()
                updateButtons()
            }
        }
        flipBtn = Ui.secondaryButton(this, "Đổi cam").apply {
            setOnClickListener {
                if (sending) return@setOnClickListener
                stopActiveCapture(discard = true)
                useFront = !useFront
                autoStart = false
                closeCamera()
                openCamera()
                updateButtons()
            }
        }
        actionBtn = Ui.primaryButton(this, "Bắt đầu").apply {
            setOnClickListener {
                if (sending) return@setOnClickListener
                if (capturing) {
                    if (mode == "video") finishVideoCapture() else finishWatchCapture()
                } else {
                    startCaptureNow()
                }
            }
        }
        cancelBtn = Ui.secondaryButton(this, "Hủy").apply {
            setOnClickListener {
                stopActiveCapture(discard = true)
                finish()
            }
        }
        bar.addView(statusView)
        bar.addView(modeBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        bar.addView(flipBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        bar.addView(actionBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        bar.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        updateButtons()
    }

    private fun modeLabel(): String = if (mode == "watch") "Chế độ: 4 ảnh" else "Chế độ: Video MP4"

    private fun updateButtons() {
        modeBtn.text = modeLabel()
        modeBtn.isEnabled = !capturing && !sending
        flipBtn.isEnabled = !capturing && !sending
        actionBtn.isEnabled = !sending
        actionBtn.text = when {
            sending -> "Đang gửi…"
            capturing -> "Dừng & Gửi"
            mode == "video" -> "Quay ${durationMs / 1000}s"
            else -> "Quan sát ${durationMs / 1000}s"
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!active || camera != null || !preview.isAvailable) return
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (mode == "video" && withAudio) perms.add(Manifest.permission.RECORD_AUDIO)
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 2)
            return
        }
        val reqGen = ++generation
        try {
            val manager = getSystemService(CameraManager::class.java)
            val wanted = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val camId = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
            } ?: manager.cameraIdList.firstOrNull() ?: error("No camera")
            val info = manager.getCameraCharacteristics(camId)
            sensorOrientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val map = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))

            previewSize = map.getOutputSizes(SurfaceTexture::class.java)
                .filter { it.width <= 1280 && it.height <= 960 }
                .maxByOrNull { it.width * it.height }
                ?: Size(1280, 720)
            previewSize?.let {
                preview.surfaceTexture?.setDefaultBufferSize(it.width, it.height)
                configureTransform(preview.width, preview.height, it)
            }

            if (mode == "watch") {
                val yuvSize = map.getOutputSizes(ImageFormat.YUV_420_888)
                    .filter { it.width in 640..1280 && it.height in 480..960 }
                    .maxByOrNull { it.width * it.height }
                    ?: Size(960, 720)
                reader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ src ->
                        val img = try { src.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                        try {
                            if (capturing && mode == "watch" && active && reqGen == generation) {
                                val elapsed = SystemClock.elapsedRealtime() - captureStartMs
                                if (elapsed >= nextSampleElapsedMs) {
                                    nextSampleElapsedMs += sampleStepMs
                                    val rot = SilentCameraCapture.uprightRotationDegrees(this@VisionCaptureActivity, sensorOrientation, useFront)
                                    val bmp = SilentCameraCapture.yuvToBitmap(img, rot, jpegQuality = 88)
                                    if (bmp != null) {
                                        val count = synchronized(collected) {
                                            collected.add((elapsed / 1000f) to bmp)
                                            collected.size
                                        }
                                        if (count >= targetFrames) {
                                            main.post { finishWatchCapture() }
                                        }
                                    }
                                }
                            }
                        } finally {
                            img.close()
                        }
                    }, camHandler)
                }
            }

            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!active || reqGen != generation || !preview.isAvailable) { device.close(); return }
                    camera = device
                    previewSurface = Surface(preview.surfaceTexture)
                    if (mode == "watch") {
                        val targets = listOf(requireNotNull(previewSurface), requireNotNull(reader).surface)
                        device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (!active || reqGen != generation || camera == null) { s.close(); return }
                                session = s
                                try {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(requireNotNull(previewSurface))
                                        addTarget(requireNotNull(reader).surface)
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                    }
                                    s.setRepeatingRequest(req.build(), null, camHandler)
                                    runOnUiThread {
                                        statusView.text = "Giơ hoặc xoay vật thể trước camera…"
                                        if (autoStart) {
                                            main.postDelayed({ if (active && !capturing && !sending) startCaptureNow() }, 700L)
                                        }
                                    }
                                } catch (_: Exception) {
                                    runOnUiThread { statusView.text = "Không khởi động được camera" }
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                runOnUiThread { statusView.text = "Lỗi cấu hình camera" }
                            }
                        }, main)
                    } else {
                        // Video preview session first; recording re-creates session with MediaRecorder surface
                        val targets = listOf(requireNotNull(previewSurface))
                        device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (!active || reqGen != generation || camera == null) { s.close(); return }
                                session = s
                                try {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(requireNotNull(previewSurface))
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                    }
                                    s.setRepeatingRequest(req.build(), null, camHandler)
                                    runOnUiThread {
                                        statusView.text = "Sẵn sàng quay video MP4 (${durationMs / 1000}s) gửi Eddy"
                                        if (autoStart) {
                                            main.postDelayed({ if (active && !capturing && !sending) startCaptureNow() }, 750L)
                                        }
                                    }
                                } catch (_: Exception) {
                                    runOnUiThread { statusView.text = "Không mở được preview video" }
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                runOnUiThread { statusView.text = "Lỗi cấu hình preview video" }
                            }
                        }, main)
                    }
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); if (reqGen == generation) camera = null }
                override fun onError(device: CameraDevice, error: Int) { device.close(); if (reqGen == generation) camera = null }
            }, main)
        } catch (e: Exception) {
            Log.w(TAG, "openCamera failed: ${e.javaClass.simpleName}: ${e.message}")
            statusView.text = "Không mở được camera"
        }
    }

    private fun startCaptureNow() {
        if (capturing || sending || camera == null) return
        if (mode == "watch") {
            synchronized(collected) {
                collected.forEach { if (!it.second.isRecycled) it.second.recycle() }
                collected.clear()
            }
            captureStartMs = SystemClock.elapsedRealtime()
            sampleStepMs = (durationMs / targetFrames.coerceAtLeast(2)).coerceIn(600L, 2800L)
            nextSampleElapsedMs = 150L
            capturing = true
            statusView.text = "Đang chụp $targetFrames khung hình liên tiếp — hãy xoay vật thể / thao tác…"
            updateButtons()
            main.removeCallbacks(timerTick)
            main.post(timerTick)
            main.postDelayed({ if (capturing && mode == "watch") finishWatchCapture() }, durationMs + 1200L)
        } else {
            startVideoRecording()
        }
    }

    private fun startVideoRecording() {
        val device = camera ?: return
        val prevSurface = previewSurface ?: return
        val reqGen = generation
        try {
            session?.close()
            session = null
            val outFile = File(cacheDir, "eddy_clip_${System.currentTimeMillis()}.mp4")
            videoFile = outFile
            val rot = SilentCameraCapture.uprightRotationDegrees(this, sensorOrientation, useFront)
            val mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            val canAudio = withAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (canAudio) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(outFile.absolutePath)
            mr.setVideoEncodingBitRate(1_500_000)
            mr.setVideoFrameRate(24)
            mr.setVideoSize(1280, 720)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (canAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(96_000)
                mr.setAudioSamplingRate(44_100)
            }
            mr.setMaxFileSize(7_000_000L) // Stay safely under Muse's 8 MiB /fs/upload cap
            mr.setOrientationHint(rot)
            mr.prepare()
            recorder = mr
            val recSurface = mr.surface

            device.createCaptureSession(
                listOf(prevSurface, recSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (!active || reqGen != generation || camera == null) { s.close(); return }
                        session = s
                        try {
                            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(prevSurface)
                                addTarget(recSurface)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            }
                            s.setRepeatingRequest(req.build(), null, camHandler)
                            mr.start()
                            captureStartMs = SystemClock.elapsedRealtime()
                            capturing = true
                            runOnUiThread {
                                statusView.text = "Đang quay video MP4 gửi Eddy (${durationMs / 1000}s)…"
                                updateButtons()
                                main.removeCallbacks(timerTick)
                                main.post(timerTick)
                                main.removeCallbacks(finishVideoRunnable)
                                main.postDelayed(finishVideoRunnable, durationMs)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "MediaRecorder start failed: ${e.javaClass.simpleName}: ${e.message}")
                            runOnUiThread {
                                statusView.text = "Không bắt đầu được quay video — thử chế độ 4 ảnh nhé"
                                stopActiveCapture(discard = true)
                            }
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        runOnUiThread {
                            statusView.text = "Lỗi phiên quay video"
                            stopActiveCapture(discard = true)
                        }
                    }
                },
                main,
            )
        } catch (e: Exception) {
            Log.w(TAG, "prepare MediaRecorder failed: ${e.javaClass.simpleName}: ${e.message}")
            statusView.text = "Lỗi chuẩn bị quay video: ${e.javaClass.simpleName}"
            stopActiveCapture(discard = true)
        }
    }

    private fun finishWatchCapture() {
        if (!capturing || sending) return
        capturing = false
        sending = true
        main.removeCallbacks(timerTick)
        updateButtons()
        val frames = synchronized(collected) {
            val copy = collected.toList()
            collected.clear()
            copy
        }
        if (frames.isEmpty()) {
            sending = false
            statusView.text = "Chưa chụp được khung hình — thử lại nhé"
            updateButtons()
            return
        }
        statusView.text = "Đang ghép chuỗi ${frames.size} khung hình gửi Eddy…"
        badgeView.text = "ĐANG GỬI EDDY…"
        RobotState.setFace(RobotState.Mood.THINKING, "Eddy đang xem chuỗi ${frames.size} khung hình vừa quay…", ttlMs = 45_000L)
        closeCamera()

        val prompt = promptText
        val speak = speakReply && !CallSession.isLive()
        val openCall = openCallAfter && !CallSession.isLive()
        val appCtx = applicationContext

        uploadExec.execute {
            try {
                val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val jpeg = stitchStoryboard(frames, "EddyDesk Quan sát (${frames.size} khung · $timeStr)")
                frames.forEach { if (!it.second.isRecycled) it.second.recycle() }
                sendStoryboardToEddy(appCtx, jpeg, prompt, speak = speak, openCall = openCall)
            } catch (e: Exception) {
                Log.w(TAG, "Watch send failed: ${e.javaClass.simpleName}: ${e.message}")
                frames.forEach { if (!it.second.isRecycled) it.second.recycle() }
                RobotState.setFace(RobotState.Mood.IDLE, "Gửi chuỗi hình thất bại", ttlMs = 5000L)
            }
        }
        finish()
    }

    private fun finishVideoCapture() {
        if (!capturing || sending) return
        capturing = false
        sending = true
        main.removeCallbacks(timerTick)
        main.removeCallbacks(finishVideoRunnable)
        updateButtons()
        statusView.text = "Đang tách khung hình & tải video MP4 lên Eddy…"
        badgeView.text = "ĐANG TẢI VIDEO…"

        val clipFile = videoFile
        try { session?.stopRepeating() } catch (_: Exception) { }
        try { recorder?.stop() } catch (e: Exception) {
            Log.w(TAG, "recorder.stop: ${e.javaClass.simpleName}")
        }
        try { recorder?.reset(); recorder?.release() } catch (_: Exception) { }
        recorder = null
        closeCamera()

        if (clipFile == null || !clipFile.isFile || clipFile.length() < 4096L) {
            sending = false
            RobotState.setFace(RobotState.Mood.IDLE, "Video quá ngắn hoặc lỗi ghi", ttlMs = 5000L)
            finish()
            return
        }

        val sizeKb = clipFile.length() / 1024
        RobotState.setFace(RobotState.Mood.THINKING, "Đang gửi video (${sizeKb} KB) + khung hình cho Eddy…", ttlMs = 55_000L)

        val prompt = promptText
        val speak = speakReply && !CallSession.isLive()
        val openCall = openCallAfter && !CallSession.isLive()
        val appCtx = applicationContext

        uploadExec.execute {
            try {
                val frames = extractVideoKeyframes(clipFile, 4)
                val mp4Bytes = clipFile.readBytes()
                val stamp = SimpleDateFormat("HHmmss", Locale.getDefault()).format(Date())
                val remoteName = "video_$stamp.mp4"

                Startup.ensurePython(appCtx)
                val chatMod = Python.getInstance().getModule("androidtv.chat")
                val upRaw = chatMod.callAttr("upload_json", remoteName, mp4Bytes, "video/mp4", true).toString()
                val upRes = try { JSONObject(upRaw) } catch (_: Exception) { JSONObject() }
                val vmPath = upRes.optString("path", "")

                val fullPrompt = buildString {
                    append(prompt)
                    if (vmPath.isNotEmpty()) {
                        append("\n[File video MP4 đầy đủ (${mp4Bytes.size / 1024} KB) đã tải lên VM tại: ")
                        append(vmPath)
                        append(" — em có thể xem ảnh 4 khung đính kèm để trả lời ngay, hoặc phân tích sâu file MP4 bằng ffmpeg nếu cần.]")
                    }
                }
                if (frames.isNotEmpty()) {
                    val jpeg = stitchStoryboard(frames, "EddyDesk Video MP4 (${mp4Bytes.size / 1024} KB · $stamp)")
                    frames.forEach { if (!it.second.isRecycled) it.second.recycle() }
                    sendStoryboardToEddy(appCtx, jpeg, fullPrompt, speak = speak, openCall = openCall)
                } else {
                    ChatClient.sender.send(fullPrompt, null, null, null, 45)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Video upload/send failed: ${e.javaClass.simpleName}: ${e.message}")
                RobotState.setFace(RobotState.Mood.IDLE, "Không gửi được video cho Eddy", ttlMs = 5000L)
            } finally {
                try { clipFile.delete() } catch (_: Exception) { }
            }
        }
        finish()
    }

    private fun extractVideoKeyframes(file: File, count: Int): List<Pair<Float, Bitmap>> {
        val out = mutableListOf<Pair<Float, Bitmap>>()
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 3000L
            val safeDur = durMs.coerceAtLeast(400L)
            for (i in 0 until count) {
                val frac = if (count <= 1) 0.5 else i.toDouble() / (count - 1).toDouble() * 0.92
                val us = (safeDur * frac * 1000.0).toLong()
                val bmp = mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (bmp != null) {
                    out.add((us / 1_000_000f) to bmp)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "extractVideoKeyframes failed: ${e.javaClass.simpleName}")
        } finally {
            try { mmr.release() } catch (_: Exception) { }
        }
        return out
    }

    private fun sendStoryboardToEddy(
        appCtx: android.content.Context,
        jpeg: ByteArray,
        prompt: String,
        speak: Boolean,
        openCall: Boolean,
    ) {
        Startup.ensurePython(appCtx)
        val raw = Python.getInstance().getModule("androidtv.proactive")
            .callAttr("send_vision_image", jpeg, prompt, speak, openCall, "storyboard.jpg")
            .toString()
        val res = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        if (!res.optBoolean("ok")) {
            RobotState.setFace(RobotState.Mood.IDLE, "Không gửi được hình: ${res.optString("error", "chưa kết nối")}", ttlMs = 6000L)
        }
    }

    private fun stopActiveCapture(discard: Boolean) {
        capturing = false
        main.removeCallbacks(timerTick)
        main.removeCallbacks(finishVideoRunnable)
        try { recorder?.stop() } catch (_: Exception) { }
        try { recorder?.reset(); recorder?.release() } catch (_: Exception) { }
        recorder = null
        if (discard) {
            synchronized(collected) {
                collected.forEach { if (!it.second.isRecycled) it.second.recycle() }
                collected.clear()
            }
            try { videoFile?.delete() } catch (_: Exception) { }
            videoFile = null
        }
    }

    private fun closeCamera() {
        generation++
        try { session?.close() } catch (_: Exception) { }
        session = null
        try { camera?.close() } catch (_: Exception) { }
        camera = null
        try { reader?.close() } catch (_: Exception) { }
        reader = null
        try { previewSurface?.release() } catch (_: Exception) { }
        previewSurface = null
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

    override fun onResume() { super.onResume(); active = true; openCamera() }
    override fun onStop() { active = false; stopActiveCapture(discard = !sending); closeCamera(); super.onStop() }
    override fun onDestroy() { camThread.quitSafely(); super.onDestroy() }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { openCamera() }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {
        previewSize?.let { configureTransform(w, h, it) }
    }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { closeCamera(); return true }
}
