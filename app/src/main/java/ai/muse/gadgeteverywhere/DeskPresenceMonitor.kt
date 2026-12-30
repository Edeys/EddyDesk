package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Smart, low-frequency front-camera security & presence monitor for Pixel 4:
 *
 * 1) Strictly limited to at most [SecuritySchedule.MAX_DAILY_CHECKS] (3) automatic camera checks
 *    per calendar day across Morning / Afternoon / Evening windows with >= 3-hour spacing
 *    (persisted in AppSettings so restarts never exceed 3 checks/day).
 * 2) Each check captures a crisp 3-frame high-res burst (960x720+) after AE/AWB stabilization,
 *    then closes the camera immediately before running offline multi-face ArcFace + Flip-TTA +
 *    quality/pose/lighting consensus verification in [FaceIdEngine.identifyBurst].
 * 3) Owner -> triggers daily briefing if due and safely adapts to new lighting/glasses.
 *    Family -> polite silent callback (hides private work, no stranger alert).
 *    Stranger -> only when >= 2 quality-verified frontal frames & fused consensus embedding stay
 *    below threshold with ZERO owner/family in frame -> silent high-res JPEG alert to Muse.
 */
class DeskPresenceMonitor(
    private val context: Context,
    private val onReturnToDesk: () -> Unit,
    private val onPeriodicCheckin: () -> Unit = {},
    private val onDailyBriefing: (kind: String) -> Unit = {},
    private val onFamilyDetected: (name: String) -> Unit = {},
    private val onStrangerDetected: (jpegBytes: ByteArray, ownerSim: Float, checkInfo: String) -> Unit = { _, _, _ -> },
) {
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private val mlExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "muse-presence-id").apply { isDaemon = true } }
    @Volatile private var running = false
    @Volatile private var peeking = false
    @Volatile private var lastPresentMs = SystemClock.elapsedRealtime()
    @Volatile private var wasAway = false
    val away get() = wasAway
    @Volatile private var lastGreetMs = 0L
    @Volatile private var lastCheckinMs = SystemClock.elapsedRealtime()
    @Volatile private var dailyRetryAfterMs = 0L
    @Volatile private var lastFamilyGreetMs = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            maybePeek()
            main.postDelayed(this, SCHEDULER_POLL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        thread = HandlerThread("muse-presence").apply { start() }
        worker = Handler(thread!!.looper)
        main.removeCallbacks(tick)
        main.postDelayed(tick, INITIAL_POLL_DELAY_MS)
    }

    fun stop() {
        running = false
        main.removeCallbacks(tick)
        thread?.quitSafely()
        thread = null
        worker = null
    }

    /** Called on user touch, wave, or active voice call. Returns true if user just returned from away. */
    fun markPresent(triggerGreetingIfReturned: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        val returned = wasAway && (now - lastPresentMs >= AWAY_THRESHOLD_MS)
        lastPresentMs = now
        if (returned) {
            wasAway = false
            if (triggerGreetingIfReturned && canGreetNow(now)) {
                lastGreetMs = now
                main.post { onReturnToDesk() }
                return true
            }
        }
        return false
    }

    private fun canGreetNow(now: Long): Boolean {
        if (RobotState.isQuietHours() || RobotState.thermalCoolDown || WakeWord.isMuted()) return false
        if (PomodoroTimer.isFocusDnd()) return false
        if (MuseWork.mode != 0 || !RobotState.eddyProactiveVoiceEnabled(context)) return false
        if (!FaceIdEngine.hasOwnerEnrolled(context) && !RobotState.proactiveAutoCallEnabled(context)) return false
        if (CallSession.isActive() || RobotState.approvalPending || DeskReading.current.active) return false
        if (lastGreetMs > 0L && now - lastGreetMs < GREET_COOLDOWN_MS) return false
        val conn = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
        return conn == "connected"
    }

    private fun canPeriodicCheckinNow(now: Long): Boolean {
        if (!canGreetNow(now) || !RobotState.proactiveAutoCallEnabled(context)) return false
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (hour !in 7..21) return false
        if (now - lastCheckinMs < PERIODIC_CHECKIN_MS) return false
        if (now - RobotState.lastInteractionMs < IDLE_BEFORE_CHECKIN_MS) return false
        return true
    }

    fun noteCheckinSent() {
        val now = SystemClock.elapsedRealtime()
        lastCheckinMs = now
        lastGreetMs = now
    }

    @SuppressLint("MissingPermission")
    private fun maybePeek() {
        if (!running || peeking) return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (RobotState.thermalCoolDown || RobotState.onLowBattery || DeskReading.current.active) return
        if (PomodoroTimer.isFocusDnd()) return
        if (CallSession.isActive() || RobotState.approvalPending) {
            lastPresentMs = nowElapsed
            wasAway = false
            return
        }
        val securityArmed = FaceIdEngine.hasOwnerEnrolled(context) && FaceIdEngine.isStrangerAlertEnabled(context)
        if (!securityArmed && !RobotState.dailyBriefingEnabled(context)) return
        if (!securityArmed && (RobotState.isQuietHours() || MuseWork.mode != 0)) return
        val sinceInteraction = (nowElapsed - RobotState.lastInteractionMs).coerceAtLeast(0L)
        val slot = SecuritySchedule.dueSlotNow(context, sinceUserActivityMs = sinceInteraction) ?: return
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val w = worker ?: return
        peeking = true
        val needFaceId = FaceIdEngine.hasOwnerEnrolled(context)
        Log.i(TAG, "Starting scheduled check slot=${slot.id} (${slot.labelVi}), faceId=$needFaceId")
        w.post { runSmartDeskCheck(slot, needFaceId) }
    }

    @SuppressLint("MissingPermission")
    private fun runSmartDeskCheck(slot: SecuritySchedule.Slot, needFaceId: Boolean) {
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        val finished = AtomicBoolean(false)
        val w = worker ?: run { peeking = false; return }
        val capturedBitmaps = mutableListOf<Bitmap>()
        val ispSawFace = AtomicBoolean(false)
        val aeConverged = AtomicBoolean(false)
        val startedMs = SystemClock.elapsedRealtime()

        fun finish(faceSeen: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            try { session?.close() } catch (_: Exception) { }
            try { device?.close() } catch (_: Exception) { }
            try { reader?.close() } catch (_: Exception) { }
            val framesCopy = synchronized(capturedBitmaps) {
                val copy = capturedBitmaps.toList()
                capturedBitmaps.clear()
                copy
            }
            peeking = false

            if (!faceSeen && framesCopy.isEmpty()) {
                val updated = SecuritySchedule.recordCheck(context, slot.id, "no_face")
                Log.i(TAG, "Check ${updated.count}/${SecuritySchedule.MAX_DAILY_CHECKS} (${slot.id}): desk empty")
                val now = SystemClock.elapsedRealtime()
                if (!wasAway && now - lastPresentMs >= AWAY_THRESHOLD_MS) {
                    wasAway = true
                }
                return
            }

            if (!needFaceId) {
                framesCopy.forEach { if (!it.isRecycled) it.recycle() }
                SecuritySchedule.recordCheck(context, slot.id, "present_unenrolled")
                handleOwnerPresent()
                return
            }

            // Camera is already closed; evaluate burst offline on ML worker thread.
            mlExecutor.execute {
                try {
                    val burst = FaceIdEngine.identifyBurst(context.applicationContext, framesCopy, allowAdaptOwner = true)
                    val res = burst.result
                    val updated = SecuritySchedule.recordCheck(context, slot.id, res.role)
                    Log.i(
                        TAG,
                        "Check ${updated.count}/${SecuritySchedule.MAX_DAILY_CHECKS} (${slot.id}): " +
                            "role=${res.role} sim=${"%.3f".format(res.similarity)} quality=${res.qualityNote} " +
                            "frames=${burst.totalFramesEvaluated} strangerFrames=${burst.verifiedStrangerFrames}",
                    )
                    when (res.role) {
                        "owner", "unenrolled" -> handleOwnerPresent()
                        "family" -> {
                            val now = SystemClock.elapsedRealtime()
                            lastPresentMs = now
                            wasAway = false
                            if (now - lastFamilyGreetMs >= FAMILY_COOLDOWN_MS) {
                                lastFamilyGreetMs = now
                                main.post { onFamilyDetected(res.name) }
                            }
                        }
                        "stranger" -> {
                            val alertEnabled = FaceIdEngine.isStrangerAlertEnabled(context.applicationContext)
                            val photo = burst.bestFrame
                            if (alertEnabled && burst.verifiedStrangerFrames >= 2 && photo != null && !photo.isRecycled) {
                                val jpeg = SilentCameraCapture.bitmapToJpeg(photo, quality = 86, maxEdge = 1080)
                                val info = "Lượt ${updated.count}/${SecuritySchedule.MAX_DAILY_CHECKS} · ${slot.labelVi} · " +
                                    "xác thực ${burst.verifiedStrangerFrames}/${burst.totalFramesEvaluated} khung (${res.qualityNote})"
                                Log.w(TAG, "STRANGER CONFIRMED ($info, ownerSim=${"%.3f".format(res.bestOwnerSim)}, ${jpeg.size / 1024} KB)")
                                main.post { onStrangerDetected(jpeg, res.bestOwnerSim, info) }
                            }
                        }
                        "no_face" -> {
                            val now = SystemClock.elapsedRealtime()
                            if (!wasAway && now - lastPresentMs >= AWAY_THRESHOLD_MS) wasAway = true
                        }
                        else -> {
                            // uncertain (side profile / dim / blurry / single frame): stay quiet, zero false alerts.
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Face ID burst check error: ${e.javaClass.simpleName}")
                } finally {
                    framesCopy.forEach { if (!it.isRecycled) it.recycle() }
                }
            }
        }

        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            } ?: run { finish(false); return }
            val chars = manager.getCameraCharacteristics(id)
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val rotDeg = SilentCameraCapture.uprightRotationDegrees(context, sensorOrient, isFront = true)
            val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
            val fdMode = when {
                CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_SIMPLE in modes -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_FULL in modes -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
            }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
            val chosen = if (needFaceId) {
                yuvSizes
                    .filter { it.width in 960..1280 && it.height in 720..960 }
                    .minByOrNull { it.width * it.height }
                    ?: yuvSizes.firstOrNull { it.width >= 640 && it.height >= 480 }
                    ?: Size(640, 480)
            } else {
                Size(320, 240)
            }

            var lastGrabMs = 0L
            reader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ src ->
                    val img = try { src.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try {
                        val elapsed = SystemClock.elapsedRealtime() - startedMs
                        val readyForExposure = (aeConverged.get() && elapsed >= 550L) || elapsed >= 800L
                        val shouldGrab = needFaceId && readyForExposure && !finished.get() &&
                            (ispSawFace.get() || fdMode == CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF || elapsed >= 1100L)
                        if (shouldGrab) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastGrabMs >= BURST_FRAME_GAP_MS) {
                                lastGrabMs = now
                                val bmp = SilentCameraCapture.yuvToBitmap(img, rotDeg, jpegQuality = 90)
                                if (bmp != null) {
                                    val count = synchronized(capturedBitmaps) {
                                        capturedBitmaps.add(bmp)
                                        capturedBitmaps.size
                                    }
                                    if (count >= BURST_FRAMES) {
                                        finish(true)
                                    }
                                }
                            }
                        }
                    } finally {
                        img.close()
                    }
                }, w)
            }
            w.postDelayed({ finish(ispSawFace.get() || capturedBitmaps.isNotEmpty()) }, if (needFaceId) FACE_ID_PEEK_DURATION_MS else PEEK_DURATION_MS)
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (finished.get() || !running) { cam.close(); return }
                    device = cam
                    try {
                        val target = requireNotNull(reader).surface
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (finished.get() || !running) { s.close(); return }
                                session = s
                                try {
                                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(target)
                                        if (fdMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                                            set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, fdMode)
                                        }
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                                    }
                                    s.setRepeatingRequest(
                                        req.build(),
                                        object : CameraCaptureSession.CaptureCallback() {
                                            override fun onCaptureCompleted(
                                                cs: CameraCaptureSession,
                                                r: CaptureRequest,
                                                result: TotalCaptureResult,
                                            ) {
                                                val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                                                if (aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                                    aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                                                ) {
                                                    aeConverged.set(true)
                                                }
                                                val faces = result.get(CaptureResult.STATISTICS_FACES)
                                                if (faces != null && faces.isNotEmpty()) {
                                                    ispSawFace.set(true)
                                                    if (!needFaceId) {
                                                        finish(true)
                                                    }
                                                }
                                            }
                                        },
                                        w,
                                    )
                                } catch (_: Exception) {
                                    finish(false)
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) = finish(false)
                        }, w)
                    } catch (_: Exception) {
                        finish(false)
                    }
                }

                override fun onDisconnected(cam: CameraDevice) { cam.close(); finish(false) }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); finish(false) }
            }, w)
        } catch (_: Exception) {
            finish(false)
        }
    }

    private fun pendingDailyBriefingKind(): String? {
        if (MuseWork.mode != 0 || !RobotState.dailyBriefingEnabled(context) || WakeWord.isMuted()) return null
        if (RobotState.isQuietHours() || RobotState.thermalCoolDown) return null
        if (PomodoroTimer.isFocusDnd()) return null
        if (!RobotState.eddyProactiveVoiceEnabled(context)) return null
        if (CallSession.isActive() || RobotState.approvalPending || DeskReading.current.active) return null
        if (SystemClock.elapsedRealtime() < dailyRetryAfterMs) return null
        val conn = DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState
        if (conn != "connected") return null
        val cal = java.util.Calendar.getInstance()
        val mins = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        return when {
            mins in (7 * 60 + 30)..(11 * 60 + 30) && !RobotState.hasRunDailyBriefingToday(context, "morning") -> "morning"
            mins in (18 * 60)..(20 * 60 + 45) && !RobotState.hasRunDailyBriefingToday(context, "evening") -> "evening"
            else -> null
        }
    }

    private fun handleOwnerPresent() {
        val now = SystemClock.elapsedRealtime()
        val returned = wasAway && (now - lastPresentMs >= AWAY_THRESHOLD_MS)
        lastPresentMs = now
        wasAway = false
        val dailyKind = pendingDailyBriefingKind()
        if (dailyKind != null) {
            // A camera observation is not a delivery receipt. Throttle failed attempts.
            dailyRetryAfterMs = now + 15 * 60_000L
            lastGreetMs = now
            lastCheckinMs = now
            Log.i(TAG, "Owner present in $dailyKind window -> triggering daily Eddy briefing")
            main.post { onDailyBriefing(dailyKind) }
            return
        }
        if (returned && canGreetNow(now)) {
            lastGreetMs = now
            lastCheckinMs = now
            Log.i(TAG, "Owner returned to desk -> triggering proactive Eddy check-in")
            main.post { onReturnToDesk() }
        } else if (canPeriodicCheckinNow(now)) {
            lastCheckinMs = now
            lastGreetMs = now
            Log.i(TAG, "Owner present & quiet >= 25m -> triggering periodic Eddy check-in")
            main.post { onPeriodicCheckin() }
        }
    }

    companion object {
        private const val TAG = "DeskPresence"
        private const val INITIAL_POLL_DELAY_MS = 2L * 60_000L
        private const val SCHEDULER_POLL_MS = 5L * 60_000L
        private const val PEEK_DURATION_MS = 1_200L
        private const val FACE_ID_PEEK_DURATION_MS = 2_600L
        private const val BURST_FRAMES = 3
        private const val BURST_FRAME_GAP_MS = 320L
        private const val AWAY_THRESHOLD_MS = 6 * 60_000L
        private const val GREET_COOLDOWN_MS = 20 * 60_000L
        private const val PERIODIC_CHECKIN_MS = 45 * 60_000L
        private const val IDLE_BEFORE_CHECKIN_MS = 25 * 60_000L
        private const val FAMILY_COOLDOWN_MS = 30 * 60_000L
    }
}
