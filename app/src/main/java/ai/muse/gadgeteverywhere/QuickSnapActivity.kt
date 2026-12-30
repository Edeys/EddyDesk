package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject
import java.io.File

/**
 * 1-tap or voice-invoked (`robot.snap`) "Look at this" camera for the Pixel 4 Desk Robot.
 * Defaults to the front camera facing the desk, auto-captures after 1.5s, resizes via ImagePrep.forMuse, and sends straight to Eddy.
 */
@Suppress("DEPRECATION")
class QuickSnapActivity : Activity(), TextureView.SurfaceTextureListener {
    private lateinit var preview: TextureView
    private lateinit var status: TextView
    private val thread = HandlerThread("muse-quicksnap")
    private lateinit var worker: Handler
    private val main = Handler(Looper.getMainLooper())
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var surface: Surface? = null
    private var previewSize: Size? = null
    private var useFront = true
    private var promptText = DEFAULT_PROMPT
    private var orientation = 0
    @Volatile private var active = false
    @Volatile private var snapped = false
    @Volatile private var generation = 0

    private val autoSnap = Runnable { if (active && !snapped && camera != null) capture() }

    companion object {
        private const val DEFAULT_PROMPT =
            "Nhìn ảnh vừa chụp từ camera trước trên bàn làm việc này giúp anh và trả lời ngắn gọn bằng tiếng Việt nhé."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        intent.getStringExtra("request")?.let { raw ->
            try {
                val req = JSONObject(raw)
                val p = req.optString("prompt", "").trim()
                if (p.isNotEmpty()) promptText = p
                useFront = req.optString("lens", "front").lowercase() != "back"
            } catch (_: Exception) { }
        }
        thread.start()
        worker = Handler(thread.looper)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = TextureView(this).apply { surfaceTextureListener = this@QuickSnapActivity }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xCC0A0C10.toInt())
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        status = TextView(this).apply {
            text = "Đưa món đồ trước camera — tự chụp gửi Eddy sau 1.5 giây…"
            textSize = 16f
            setTextColor(0xFFF2F3F5.toInt())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val flipBtn = Ui.secondaryButton(this, "Đổi cam").apply {
            setOnClickListener {
                main.removeCallbacks(autoSnap)
                useFront = !useFront
                snapped = false
                closeCamera()
                openCamera()
            }
        }
        val snapNowBtn = Ui.primaryButton(this, "Chụp ngay").apply {
            setOnClickListener {
                main.removeCallbacks(autoSnap)
                if (!snapped) capture()
            }
        }
        val cancelBtn = Ui.secondaryButton(this, "Hủy").apply {
            setOnClickListener { finish() }
        }
        bar.addView(status)
        bar.addView(flipBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        bar.addView(snapNowBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        bar.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!active || camera != null || !preview.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        val reqGen = ++generation
        try {
            val manager = getSystemService(CameraManager::class.java)
            val wanted = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
            } ?: manager.cameraIdList.firstOrNull() ?: error("No camera")
            val info = manager.getCameraCharacteristics(id)
            orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val map = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
            val sizes = map.getOutputSizes(ImageFormat.JPEG)
            val size = sizes.filter { it.width <= 1600 && it.height <= 1600 }.maxByOrNull { it.width * it.height }
                ?: sizes.minBy { it.width * it.height }
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ source ->
                    try {
                        source.acquireLatestImage()?.use { image ->
                            if (!active || reqGen != generation) return@use
                            val buf = image.planes[0].buffer
                            val raw = ByteArray(buf.remaining())
                            buf.get(raw)
                            val file = File(cacheDir, "quicksnap.jpg")
                            file.writeBytes(raw)
                            val (jpegBytes, mime) = ImagePrep.forMuse(this@QuickSnapActivity, Uri.fromFile(file))
                            runOnUiThread {
                                status.text = "Đang gửi ảnh cho Eddy…"
                                RobotState.setFace(RobotState.Mood.THINKING, "Eddy đang xem ảnh vừa chụp…", ttlMs = 45_000L)
                            }
                            val speak = !CallSession.isLive()
                            val appCtx = applicationContext
                            Thread({
                                try {
                                    Startup.ensurePython(appCtx)
                                    val rawRes = com.chaquo.python.Python.getInstance()
                                        .getModule("androidtv.proactive")
                                        .callAttr("send_vision_image", jpegBytes, promptText, speak, false, "quicksnap.jpg")
                                        .toString()
                                    val result = JSONObject(rawRes)
                                    if (!result.optBoolean("ok")) {
                                        RobotState.setFace(RobotState.Mood.IDLE, "Không gửi được ảnh: ${ErrorText.safe(appCtx, result.optString("error"))}", ttlMs = 6000L)
                                    }
                                } catch (_: Exception) {
                                    ChatClient.sender.send(promptText, jpegBytes, mime, null, 60)
                                }
                            }, "quicksnap-send").start()
                            runOnUiThread { finish() }
                        }
                    } catch (_: Exception) {
                        runOnUiThread { status.text = "Chụp ảnh lỗi — thử lại hoặc bấm Hủy"; snapped = false }
                    }
                }, worker)
            }
            previewSize = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width <= 1280 }.maxByOrNull { it.width * it.height }
            previewSize?.let {
                preview.surfaceTexture?.setDefaultBufferSize(it.width, it.height)
                configureTransform(preview.width, preview.height, it)
            }
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!active || reqGen != generation || !preview.isAvailable) { device.close(); return }
                    camera = device
                    surface = Surface(preview.surfaceTexture)
                    device.createCaptureSession(listOf(requireNotNull(surface), requireNotNull(reader).surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(value: CameraCaptureSession) {
                            if (!active || reqGen != generation || camera == null) { value.close(); return }
                            session = value
                            try {
                                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(requireNotNull(surface)) }
                                value.setRepeatingRequest(req.build(), null, worker)
                                main.removeCallbacks(autoSnap)
                                main.postDelayed(autoSnap, 1500L)
                            } catch (_: Exception) {
                                runOnUiThread { status.text = "Không mở được camera" }
                            }
                        }
                        override fun onConfigureFailed(value: CameraCaptureSession) {
                            runOnUiThread { status.text = "Không cấu hình được camera" }
                        }
                    }, main)
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); if (reqGen == generation) camera = null }
                override fun onError(device: CameraDevice, error: Int) { device.close(); if (reqGen == generation) camera = null }
            }, main)
        } catch (_: Exception) {
            status.text = "Không mở được camera"
        }
    }

    private fun capture() {
        val device = camera ?: return
        val s = session ?: return
        snapped = true
        status.text = "Đang chụp…"
        try {
            val rotation = when (windowManager.defaultDisplay.rotation) {
                Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
            }
            val jpegOrientation = if (useFront) (orientation + rotation) % 360 else (orientation - rotation + 360) % 360
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(requireNotNull(reader).surface)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            }
            s.capture(req.build(), null, worker)
        } catch (_: Exception) {
            snapped = false
            status.text = "Chụp thất bại — bấm Chụp ngay để thử lại"
        }
    }

    private fun closeCamera() {
        generation++
        main.removeCallbacks(autoSnap)
        session?.close(); session = null
        camera?.close(); camera = null
        reader?.close(); reader = null
        surface?.release(); surface = null
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int, size: Size) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = windowManager.defaultDisplay.rotation
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, size.height.toFloat(), size.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewHeight.toFloat() / size.height, viewWidth.toFloat() / size.width)
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate(90f * (rotation - 2), centerX, centerY)
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY)
        }
        preview.setTransform(matrix)
    }

    override fun onResume() { super.onResume(); active = true; openCamera() }
    override fun onStop() { active = false; closeCamera(); super.onStop() }
    override fun onDestroy() { thread.quitSafely(); super.onDestroy() }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { openCamera() }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {
        previewSize?.let { configureTransform(w, h, it) }
    }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { closeCamera(); return true }
}
