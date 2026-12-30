package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless, zero-flash, zero-shutter-sound camera utilities for Pixel 4 Desk Robot:
 * 1) Accurate YUV_420_888 -> upright Bitmap conversion respecting Pixel 4 sensor & landscape display rotation.
 * 2) One-shot silent capture for in-call "Chụp xem", `robot.snap(silent=true)`, and `robot.who_is_there`.
 */
object SilentCameraCapture {
    private const val TAG = "SilentCam"

    fun displayRotationDegrees(context: Context): Int {
        val dm = context.getSystemService(DisplayManager::class.java)
        val rot = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_90
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    fun uprightRotationDegrees(context: Context, sensorOrientation: Int, isFront: Boolean): Int {
        val disp = displayRotationDegrees(context)
        return if (isFront) {
            (sensorOrientation + disp) % 360
        } else {
            (sensorOrientation - disp + 360) % 360
        }
    }

    /** Converts a YUV_420_888 [Image] to an upright [Bitmap] rotated by [rotationDeg] (0/90/180/270). */
    fun yuvToBitmap(image: Image, rotationDeg: Int, jpegQuality: Int = 88): Bitmap? {
        val w = image.width
        val h = image.height
        val nv21 = yuv420ToNv21(image) ?: return null
        val baos = ByteArrayOutputStream()
        val ok = YuvImage(nv21, ImageFormat.NV21, w, h, null)
            .compressToJpeg(Rect(0, 0, w, h), jpegQuality, baos)
        if (!ok) return null
        val bytes = baos.toByteArray()
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val deg = ((rotationDeg % 360) + 360) % 360
        if (deg == 0) return raw
        val matrix = Matrix().apply { postRotate(deg.toFloat()) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    fun bitmapToJpeg(bitmap: Bitmap, quality: Int = 84, maxEdge: Int = 1280): ByteArray {
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > maxEdge) {
            val ratio = maxEdge.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        return try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 95), out)
            out.toByteArray()
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray? {
        if (image.planes.size < 3) return null
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val out = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        var pos = 0
        if (yPixStride == 1 && yRowStride == width) {
            yBuf.position(0)
            yBuf.get(out, 0, ySize)
            pos = ySize
        } else {
            val row = ByteArray(yRowStride)
            for (r in 0 until height) {
                yBuf.position(r * yRowStride)
                val len = minOf(yRowStride, yBuf.remaining())
                yBuf.get(row, 0, len)
                if (yPixStride == 1) {
                    System.arraycopy(row, 0, out, pos, width)
                    pos += width
                } else {
                    for (c in 0 until width) {
                        out[pos++] = row[c * yPixStride]
                    }
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vBuf = vPlane.buffer
        val uBuf = uPlane.buffer
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride

        for (r in 0 until chromaHeight) {
            val vRowStart = r * vRowStride
            val uRowStart = r * uRowStride
            for (c in 0 until chromaWidth) {
                val vIdx = vRowStart + c * vPixStride
                val uIdx = uRowStart + c * uPixStride
                out[pos++] = if (vIdx < vBuf.limit()) vBuf.get(vIdx) else 128.toByte()
                out[pos++] = if (uIdx < uBuf.limit()) uBuf.get(uIdx) else 128.toByte()
            }
        }
        return out
    }

    /**
     * Captures a single silent upright [Bitmap] from the front (or back) camera on a background thread.
     * Lets AE settle for ~550ms so indoor desk lighting looks crisp and natural.
     */
    @SuppressLint("MissingPermission")
    fun captureSilentBitmap(
        context: Context,
        useFront: Boolean = true,
        timeoutMs: Long = 5000L,
    ): Bitmap? {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val thread = HandlerThread("muse-silent-cam").apply { start() }
        val worker = Handler(thread.looper)
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Bitmap?>(null)
        val done = AtomicBoolean(false)

        var camDevice: CameraDevice? = null
        var capSession: CameraCaptureSession? = null
        var reader: ImageReader? = null

        fun finish(bmp: Bitmap?) {
            if (!done.compareAndSet(false, true)) {
                bmp?.recycle()
                return
            }
            resultRef.set(bmp)
            try { capSession?.close() } catch (_: Exception) { }
            try { camDevice?.close() } catch (_: Exception) { }
            try { reader?.close() } catch (_: Exception) { }
            latch.countDown()
        }

        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val wanted = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val camId = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
            } ?: manager.cameraIdList.firstOrNull() ?: run {
                finish(null)
                thread.quitSafely()
                return null
            }
            val chars = manager.getCameraCharacteristics(camId)
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val rotDeg = uprightRotationDegrees(context, sensorOrient, useFront)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
            val chosen = yuvSizes
                .filter { it.width in 640..1280 && it.height in 480..960 }
                .maxByOrNull { it.width * it.height }
                ?: yuvSizes.firstOrNull { it.width >= 640 }
                ?: android.util.Size(640, 480)

            var frameCount = 0
            reader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ src ->
                    val img = try { src.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try {
                        frameCount++
                        // Skip first 6 frames (~450-600ms) so Auto-Exposure & Auto-White-Balance converge cleanly
                        if (frameCount >= 7 && !done.get()) {
                            val bmp = yuvToBitmap(img, rotDeg, jpegQuality = 90)
                            finish(bmp)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Silent capture frame decode error: ${e.javaClass.simpleName}")
                    } finally {
                        img.close()
                    }
                }, worker)
            }

            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (done.get()) { cam.close(); return }
                    camDevice = cam
                    try {
                        val surface = requireNotNull(reader).surface
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (done.get()) { s.close(); return }
                                capSession = s
                                try {
                                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                    }
                                    s.setRepeatingRequest(req.build(), null, worker)
                                } catch (_: Exception) {
                                    finish(null)
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) = finish(null)
                        }, worker)
                    } catch (_: Exception) {
                        finish(null)
                    }
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); finish(null) }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); finish(null) }
            }, worker)

            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done.get()) finish(null)
        } catch (e: Exception) {
            Log.w(TAG, "captureSilentBitmap failed: ${e.javaClass.simpleName}")
            finish(null)
        } finally {
            thread.quitSafely()
        }
        return resultRef.get()
    }
}
