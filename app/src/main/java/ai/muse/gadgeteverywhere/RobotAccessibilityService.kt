package ai.muse.gadgeteverywhere

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device Android UI automation (NO ROOT, NO PC).
 *
 * Security model:
 * - Cloud `phone.*` commands can inspect & control ordinary Android apps on Pixel 4
 *   (Zalo, Messenger, Chrome, Settings, etc.), but are blocked from clicking/typing inside
 *   `com.facebook.aura` so Meta Sentinel approvals ALWAYS require a physical tap by the user.
 */
class RobotAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RobotA11y"

        @Volatile
        var instance: RobotAccessibilityService? = null
            private set

        @Volatile
        var foregroundPackage: String = ""
            private set

        private val mainHandler = Handler(Looper.getMainLooper())
        private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "muse-a11y-shot").apply { isDaemon = true }
        }

        data class SomElement(
            val id: Int,
            val bounds: Rect,
            val text: String,
            val desc: String,
            val viewId: String,
            val cls: String,
            val clickable: Boolean,
            val editable: Boolean,
            val scrollable: Boolean,
            val checkable: Boolean,
            val checked: Boolean,
            val pkg: String,
        ) {
            val label: String get() = text.ifEmpty { desc }.ifEmpty { viewId }.ifEmpty { cls }
            fun toJson(): JSONObject = JSONObject()
                .put("id", id)
                .put("x", bounds.centerX())
                .put("y", bounds.centerY())
                .put("w", bounds.width())
                .put("h", bounds.height())
                .apply {
                    if (text.isNotEmpty()) put("text", text.take(180))
                    if (desc.isNotEmpty() && desc != text) put("desc", desc.take(140))
                    if (viewId.isNotEmpty()) put("res", viewId.take(80))
                    if (cls.isNotEmpty()) put("cls", cls.take(40))
                    if (clickable) put("clickable", true)
                    if (editable) put("editable", true)
                    if (checkable) put("checked", checked)
                    if (scrollable) put("scrollable", true)
                }
        }

        @Volatile
        var lastSomElements: List<SomElement> = emptyList()
            private set

        private val SCROLL_LATEST_TERMS = listOf(
            "cuộn đến tin nhắn mới nhất",
            "scroll to latest",
            "scroll to newest",
            "scroll to bottom",
            "tin nhắn mới nhất",
        )

        private val SEND_BUTTON_TERMS = listOf(
            "send", "gửi", "search", "tìm", "tìm kiếm", "go", "xong", "done",
        )

        fun isConnected(): Boolean = instance != null

        fun status(context: Context): JSONObject {
            val svc = instance
            val (w, h) = displaySize(svc ?: context)
            val direct = RobotState.approval?.let { card ->
                card.alert != null && card.alert === RobotNotificationListener.latestMuseAlert &&
                    !card.reviewOnly && card.expiresAt > System.currentTimeMillis()
            } == true
            return JSONObject()
                .put("accessibility_connected", svc != null)
                .put("notification_listener_connected", RobotNotificationListener.isConnected())
                .put("foreground_package", svc?.currentPackageName() ?: foregroundPackage)
                .put("display_width", w)
                .put("display_height", h)
                .put("approval_pending", RobotState.approvalPending)
                .put("muse_direct_approve_ready", direct)
                .put("muse_direct_deny_ready", direct)
        }

        private fun requireService(): RobotAccessibilityService =
            instance ?: error("Accessibility service is not enabled for EddyDesk")

        private fun displaySize(context: Context): Pair<Int, Int> {
            return try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = wm.currentWindowMetrics.bounds
                    b.width() to b.height()
                } else {
                    @Suppress("DEPRECATION")
                    val dm = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
                    dm.widthPixels to dm.heightPixels
                }
            } catch (_: Exception) {
                2280 to 1080
            }
        }

        private fun guardPhoneControls(svc: RobotAccessibilityService, pkg: String = svc.currentPackageName()) {
            check(pkg.isNotBlank() && pkg != svc.packageName && GadgetApplication.visibleActivity.get() == null) {
                "Phone controls are disabled on EddyDesk screens"
            }
            check(pkg != RobotState.OFFICIAL_MUSE_PACKAGE) {
                "com.facebook.aura requires physical tap on Eddy's screen (autonomous approval blocked)"
            }
        }

        fun readScreen(maxNodes: Int = 80, includeAll: Boolean = false): JSONObject {
            val svc = requireService()
            val root = svc.activeRoot() ?: error("No active window available")
            val (w, h) = displaySize(svc)
            val cap = maxNodes.coerceIn(1, 160)
            val pkg = root.packageName?.toString().orEmpty()
            val elements = mutableListOf<SomElement>()
            try {
                guardPhoneControls(svc, pkg)
                collectSomElements(root, elements, cap, includeAll, w, h, pkg)
            } finally {
                safeRecycle(root)
            }
            lastSomElements = elements.toList()
            val nodes = JSONArray()
            elements.forEach { nodes.put(it.toJson()) }
            return JSONObject()
                .put("package", pkg)
                .put("display_width", w)
                .put("display_height", h)
                .put("count", nodes.length())
                .put("nodes", nodes)
        }

        /**
         * DroidRun-style Set-of-Mark screenshot + interactive UI map (Android 11+ AccessibilityService.takeScreenshot,
         * ZERO root, ZERO MediaProjection popup). Draws numbered [1] [2] [3]... bounding boxes directly on the
         * screenshot and caches element bounds for `phone.click_id` / `phone.type_id`.
         */
        fun screenshotWithSom(
            context: Context,
            annotate: Boolean = true,
            maxElements: Int = 50,
            workspaceRelPath: String = "screenshots/screen_som.jpg",
        ): JSONObject {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                throw IllegalStateException("phone.screenshot requires Android 11+")
            }
            val svc = requireService()
            guardPhoneControls(svc)
            val (dispW, dispH) = displaySize(svc)
            val cap = maxElements.coerceIn(1, 90)

            // 1) Collect interactive Set-of-Mark elements from active window
            val elements = mutableListOf<SomElement>()
            var pkg = foregroundPackage
            val root = svc.activeRoot()
            if (root != null) {
                try {
                    pkg = root.packageName?.toString().orEmpty().ifBlank { foregroundPackage }
                    guardPhoneControls(svc, pkg)
                    collectSomElements(root, elements, cap, includeAll = true, screenW = dispW, screenH = dispH, pkg = pkg)
                } finally {
                    safeRecycle(root)
                }
            }
            lastSomElements = elements.toList()

            // 2) Capture raw screen via Android 11+ AccessibilityService.takeScreenshot
            val bmpRef = AtomicReference<Bitmap?>(null)
            val errRef = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hb = screenshot.hardwareBuffer
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            if (wrapped != null) {
                                bmpRef.set(wrapped.copy(Bitmap.Config.ARGB_8888, true))
                                wrapped.recycle()
                            } else {
                                errRef.set("wrapHardwareBuffer returned null")
                            }
                        } catch (e: Exception) {
                            errRef.set(e.javaClass.simpleName)
                        } finally {
                            try { hb.close() } catch (_: Exception) { }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        errRef.set("takeScreenshot error=$errorCode")
                        latch.countDown()
                    }
                },
            )
            check(latch.await(6, TimeUnit.SECONDS)) { "takeScreenshot timed out" }
            guardPhoneControls(svc)
            val rawBmp = bmpRef.get() ?: error(errRef.get() ?: "takeScreenshot returned no bitmap")

            // 3) Scale to crisp max 1280px edge & optionally paint Set-of-Mark boxes
            val maxEdge = 1280f
            val scale = minOf(1f, maxEdge / maxOf(rawBmp.width, rawBmp.height).coerceAtLeast(1).toFloat())
            val outW = (rawBmp.width * scale).toInt().coerceAtLeast(1)
            val outH = (rawBmp.height * scale).toInt().coerceAtLeast(1)
            val scaled = if (scale < 0.999f) {
                Bitmap.createScaledBitmap(rawBmp, outW, outH, true).also { rawBmp.recycle() }
            } else {
                rawBmp
            }
            val canvasBmp = if (scaled.isMutable) scaled else scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }

            try {
                if (annotate && elements.isNotEmpty()) {
                    val sx = canvasBmp.width.toFloat() / dispW.coerceAtLeast(1).toFloat()
                    val sy = canvasBmp.height.toFloat() / dispH.coerceAtLeast(1).toFloat()
                    drawSomOverlay(canvasBmp, elements, sx, sy)
                }
                val baos = ByteArrayOutputStream()
                canvasBmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                val jpeg = baos.toByteArray()
                val outFile = DeviceBridge.workspaceFile(context, workspaceRelPath)
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(jpeg)

                val arr = JSONArray()
                elements.forEach { arr.put(it.toJson()) }
                return JSONObject()
                    .put("package", pkg)
                    .put("display_width", dispW)
                    .put("display_height", dispH)
                    .put("image_width", canvasBmp.width)
                    .put("image_height", canvasBmp.height)
                    .put("bytes", jpeg.size)
                    .put("workspace_path", workspaceRelPath)
                    .put("annotated", annotate)
                    .put("count", elements.size)
                    .put("elements", arr)
            } finally {
                canvasBmp.recycle()
            }
        }

        private fun drawSomOverlay(bmp: Bitmap, elements: List<SomElement>, sx: Float, sy: Float) {
            val canvas = Canvas(bmp)
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.6f
            }
            val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 20f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            for (el in elements) {
                val color = when {
                    el.editable -> 0xFFF59E0B.toInt() // Amber for inputs
                    el.clickable || el.checkable -> 0xFF22C55E.toInt() // Green for clickable buttons/icons
                    else -> 0xFF38BDF8.toInt() // Sky for labeled/scrollable info
                }
                val l = (el.bounds.left * sx).coerceIn(1f, (bmp.width - 2).toFloat())
                val t = (el.bounds.top * sy).coerceIn(1f, (bmp.height - 2).toFloat())
                val r = (el.bounds.right * sx).coerceIn(l + 4f, (bmp.width - 1).toFloat())
                val b = (el.bounds.bottom * sy).coerceIn(t + 4f, (bmp.height - 1).toFloat())

                boxPaint.color = color
                canvas.drawRect(l, t, r, b, boxPaint)

                val tag = el.id.toString()
                val tw = textPaint.measureText(tag)
                val pw = tw + 12f
                val ph = 24f
                val pl = l.coerceIn(0f, (bmp.width - pw).coerceAtLeast(0f))
                val pt = (t - ph * 0.35f).coerceIn(0f, (bmp.height - ph).coerceAtLeast(0f))
                pillPaint.color = color
                canvas.drawRoundRect(RectF(pl, pt, pl + pw, pt + ph), 6f, 6f, pillPaint)
                textPaint.color = if (el.editable) Color.BLACK else Color.WHITE
                canvas.drawText(tag, pl + 6f, pt + 18f, textPaint)
            }
        }

        /** Clicks or long-presses element [id] from the latest `phone.screenshot` / `phone.read_screen` snapshot, then verifies UI response. */
        fun clickId(id: Int, longPress: Boolean = false, verifyWaitMs: Long = 350L): JSONObject {
            val svc = requireService()
            guardPhoneControls(svc)
            val el = lastSomElements.firstOrNull { it.id == id }
                ?: error("Element id=$id not found in last screen snapshot; call phone.screenshot or phone.read_screen first")
            val pkgBefore = svc.currentPackageName()
            val hashBefore = svc.quickScreenSignature()

            val cx = el.bounds.centerX().toFloat()
            val cy = el.bounds.centerY().toFloat()
            val method = if (longPress) {
                val ok = svc.dispatchStroke(cx, cy, cx, cy, 650L)
                check(ok) { "Long-press gesture was cancelled" }
                "gesture_long_press"
            } else {
                val live = svc.findLiveNodeAtBounds(el.bounds)
                if (live != null) {
                    svc.clickNodeOrTap(live, el.bounds)
                } else {
                    val ok = svc.dispatchStroke(cx, cy, cx, cy, 80L)
                    check(ok) { "Tap gesture was cancelled" }
                    "gesture_tap"
                }
            }

            val waitMs = verifyWaitMs.coerceIn(0L, 2000L)
            if (waitMs > 0L) Thread.sleep(waitMs)
            val pkgAfter = svc.currentPackageName()
            val hashAfter = svc.quickScreenSignature()
            return JSONObject()
                .put("clicked", true)
                .put("id", id)
                .put("label", el.label.take(120))
                .put("x", el.bounds.centerX())
                .put("y", el.bounds.centerY())
                .put("long_press", longPress)
                .put("method", method)
                .put("package_before", pkgBefore)
                .put("package_after", pkgAfter)
                .put("screen_changed", pkgAfter != pkgBefore || hashAfter != hashBefore)
        }

        /** Focuses element [id] from the latest screen snapshot and enters UTF-8/Vietnamese text (with Clipboard+Paste fallback). */
        fun typeId(context: Context, id: Int, text: String, submit: Boolean = false, clear: Boolean = true): JSONObject {
            require(text.length <= 4000) { "text is too long" }
            val svc = requireService()
            guardPhoneControls(svc)
            val el = lastSomElements.firstOrNull { it.id == id }
                ?: error("Element id=$id not found in last screen snapshot; call phone.screenshot or phone.read_screen first")
            // Tap to ensure focus (especially important for Zalo / Chrome WebViews / Flutter)
            svc.dispatchStroke(el.bounds.centerX().toFloat(), el.bounds.centerY().toFloat(), el.bounds.centerX().toFloat(), el.bounds.centerY().toFloat(), 75L)
            Thread.sleep(200)
            val root = svc.activeRoot() ?: error("No active window available")
            try {
                val target = svc.findLiveNodeAtBounds(el.bounds, preferEditable = true)
                    ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: findEditableNode(root, "")
                    ?: error("No editable field focused for id=$id")
                try {
                    val bounds = Rect()
                    target.getBoundsInScreen(bounds)
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    val method = setTextWithClipboardFallback(context, target, text, clear)
                    val submitted = if (submit) trySubmitEditable(svc, root, target) else false
                    return JSONObject()
                        .put("typed", true)
                        .put("id", id)
                        .put("length", text.length)
                        .put("method", method)
                        .put("submitted", submitted)
                        .put("x", bounds.centerX())
                        .put("y", bounds.centerY())
                } finally {
                    safeRecycle(target)
                }
            } finally {
                safeRecycle(root)
            }
        }

        /** Waits up to [timeoutMs] for visible text/description matching [query] to appear on screen. */
        fun waitFor(query: String, timeoutMs: Long = 6000L): JSONObject {
            val q = query.trim()
            require(q.isNotEmpty() && q.length <= 200) { "text is required" }
            val svc = requireService()
            val capMs = timeoutMs.coerceIn(500L, 15_000L)
            val start = System.currentTimeMillis()
            val qLow = q.lowercase(Locale.ROOT)
            while (System.currentTimeMillis() - start < capMs) {
                val root = svc.activeRoot()
                if (root != null) {
                    try {
                        guardPhoneControls(svc, root.packageName?.toString().orEmpty())
                        val matches = mutableListOf<MatchedNode>()
                        findMatchingNodes(root, qLow, exact = false, matches)
                        if (matches.isNotEmpty()) {
                            val best = matches.first()
                            matches.forEach { safeRecycle(it.node) }
                            return JSONObject()
                                .put("found", true)
                                .put("elapsed_ms", System.currentTimeMillis() - start)
                                .put("package", root.packageName?.toString().orEmpty())
                                .put("matched_text", best.label.take(120))
                                .put("x", best.bounds.centerX())
                                .put("y", best.bounds.centerY())
                        }
                    } finally {
                        safeRecycle(root)
                    }
                }
                Thread.sleep(250L)
            }
            return JSONObject()
                .put("found", false)
                .put("elapsed_ms", System.currentTimeMillis() - start)
                .put("package", svc.currentPackageName())
        }

        fun clickText(query: String, exact: Boolean = false, index: Int = 0): JSONObject {
            val q = query.trim()
            require(q.isNotEmpty() && q.length <= 200) { "text is required" }
            val svc = requireService()
            guardPhoneControls(svc)
            val root = svc.activeRoot() ?: error("No active window available")
            try {
                val matches = mutableListOf<MatchedNode>()
                findMatchingNodes(root, q.lowercase(Locale.ROOT), exact, matches)
                if (matches.isEmpty()) error("No element matching '$q' found on screen")
                val ordered = matches.sortedWith(
                    compareByDescending<MatchedNode> { it.exactMatch }
                        .thenByDescending { it.clickable }
                        .thenBy { it.bounds.top }
                        .thenBy { it.bounds.left },
                )
                val target = ordered[index.coerceIn(0, ordered.lastIndex)]
                for (m in ordered) {
                    if (m !== target) safeRecycle(m.node)
                }
                val method = svc.clickNodeOrTap(target.node, target.bounds)
                val cx = target.bounds.centerX()
                val cy = target.bounds.centerY()
                return JSONObject()
                    .put("clicked", true)
                    .put("matched_text", target.label.take(120))
                    .put("match_count", ordered.size)
                    .put("x", cx)
                    .put("y", cy)
                    .put("method", method)
            } finally {
                safeRecycle(root)
            }
        }

        fun tap(x: Float, y: Float, longPress: Boolean = false): JSONObject {
            val svc = requireService()
            guardPhoneControls(svc)
            val (w, h) = displaySize(svc)
            val cx = x.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
            val cy = y.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
            val dur = if (longPress) 650L else 70L
            val ok = svc.dispatchStroke(cx, cy, cx, cy, dur)
            check(ok) { "Tap gesture was cancelled" }
            return JSONObject()
                .put("tapped", true)
                .put("x", cx.toInt())
                .put("y", cy.toInt())
                .put("long_press", longPress)
        }

        fun typeText(text: String, hint: String = "", submit: Boolean = false): JSONObject {
            require(text.length <= 4000) { "text is too long" }
            val svc = requireService()
            guardPhoneControls(svc)
            val root = svc.activeRoot() ?: error("No active window available")
            try {
                val target = findEditableNode(root, hint.trim().lowercase(Locale.ROOT))
                    ?: error("No editable text field found on screen")
                try {
                    val bounds = Rect()
                    target.getBoundsInScreen(bounds)
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val method = setTextWithClipboardFallback(svc, target, text, clear = true)
                    val submitted = if (submit) trySubmitEditable(svc, root, target) else false
                    return JSONObject()
                        .put("typed", true)
                        .put("length", text.length)
                        .put("method", method)
                        .put("submitted", submitted)
                        .put("x", bounds.centerX())
                        .put("y", bounds.centerY())
                } finally {
                    safeRecycle(target)
                }
            } finally {
                safeRecycle(root)
            }
        }

        private fun setTextWithClipboardFallback(
            context: Context,
            target: AccessibilityNodeInfo,
            text: String,
            clear: Boolean,
        ): String {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return "a11y_set_text"
            }
            // Fallback for WebView / Flutter / Zalo inputs that ignore ACTION_SET_TEXT: Clipboard + ACTION_PASTE
            val pasted = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val prev = cm.primaryClip
                    cm.setPrimaryClip(ClipData.newPlainText("eddy_input", text))
                    if (clear) {
                        val existingLen = target.text?.length ?: 0
                        if (existingLen > 0) {
                            val sel = Bundle().apply {
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                            }
                            target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
                        }
                    }
                    pasted.set(target.performAction(AccessibilityNodeInfo.ACTION_PASTE))
                    if (prev != null) {
                        mainHandler.postDelayed({
                            try { cm.setPrimaryClip(prev) } catch (_: Exception) { }
                        }, 300L)
                    }
                } catch (_: Exception) {
                } finally {
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
            check(pasted.get()) { "Could not set text or paste into focused field" }
            return "clipboard_paste"
        }

        private fun trySubmitEditable(
            svc: RobotAccessibilityService,
            root: AccessibilityNodeInfo,
            target: AccessibilityNodeInfo,
        ): Boolean {
            if (Build.VERSION.SDK_INT >= 30 &&
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            ) {
                return true
            }
            val sendMatches = mutableListOf<MatchedNode>()
            for (term in SEND_BUTTON_TERMS) {
                findMatchingNodes(root, term, exact = false, sendMatches)
            }
            val sendNode = sendMatches.firstOrNull { it.clickable && it.label.length <= 24 }
            for (m in sendMatches) {
                if (m !== sendNode) safeRecycle(m.node)
            }
            if (sendNode != null) {
                svc.clickNodeOrTap(sendNode.node, sendNode.bounds)
                return true
            }
            return false
        }

        fun swipe(
            direction: String?,
            x1: Float?,
            y1: Float?,
            x2: Float?,
            y2: Float?,
            durationMs: Long = 320L,
        ): JSONObject {
            val svc = requireService()
            guardPhoneControls(svc)
            val (w, h) = displaySize(svc)
            val dur = durationMs.coerceIn(80L, 1500L)
            val (sx, sy, ex, ey) = if (!direction.isNullOrBlank()) {
                when (direction.trim().lowercase(Locale.ROOT)) {
                    "up" -> Quad(w * 0.50f, h * 0.78f, w * 0.50f, h * 0.24f)
                    "down" -> Quad(w * 0.50f, h * 0.24f, w * 0.50f, h * 0.78f)
                    "left" -> Quad(w * 0.80f, h * 0.50f, w * 0.20f, h * 0.50f)
                    "right" -> Quad(w * 0.20f, h * 0.50f, w * 0.80f, h * 0.50f)
                    else -> throw IllegalArgumentException("direction must be up, down, left, or right")
                }
            } else {
                require(x1 != null && y1 != null && x2 != null && y2 != null) {
                    "provide either direction or x1, y1, x2, y2"
                }
                Quad(
                    x1.coerceIn(1f, (w - 1).toFloat()),
                    y1.coerceIn(1f, (h - 1).toFloat()),
                    x2.coerceIn(1f, (w - 1).toFloat()),
                    y2.coerceIn(1f, (h - 1).toFloat()),
                )
            }
            val ok = svc.dispatchStroke(sx, sy, ex, ey, dur)
            check(ok) { "Swipe gesture was cancelled" }
            return JSONObject()
                .put("swiped", true)
                .put("from", JSONArray().put(sx.toInt()).put(sy.toInt()))
                .put("to", JSONArray().put(ex.toInt()).put(ey.toInt()))
                .put("duration_ms", dur)
        }

        fun nav(context: Context, action: String): JSONObject {
            val act = action.trim().lowercase(Locale.ROOT)
            if (act == "robot_face" || act == "eddy") {
                val intent = Intent(context, RobotFaceActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
                context.startActivity(intent)
                return JSONObject().put("ok", true).put("action", "robot_face")
            }
            val svc = requireService()
            guardPhoneControls(svc)
            val globalId = when (act) {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                else -> throw IllegalArgumentException("action must be back, home, recents, notifications, or robot_face")
            }
            val ok = svc.performGlobalAction(globalId)
            check(ok) { "Navigation action '$act' failed" }
            return JSONObject().put("performed", true).put("action", act)
        }

        private data class Quad(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

        private data class MatchedNode(
            val node: AccessibilityNodeInfo,
            val label: String,
            val bounds: Rect,
            val clickable: Boolean,
            val exactMatch: Boolean,
        )

        private fun collectSomElements(
            node: AccessibilityNodeInfo,
            out: MutableList<SomElement>,
            maxNodes: Int,
            includeAll: Boolean,
            screenW: Int,
            screenH: Int,
            pkg: String,
        ) {
            if (out.size >= maxNodes) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val onScreen = rect.width() >= 10 && rect.height() >= 10 &&
                rect.right > 0 && rect.bottom > 0 && rect.left < screenW && rect.top < screenH

            if (node.isPassword) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val id = node.viewIdResourceName?.substringAfter('/')?.trim().orEmpty()
            val cls = node.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
            val isFullScreenContainer = rect.width() > screenW * 0.94 && rect.height() > screenH * 0.90 &&
                text.isEmpty() && desc.isEmpty() && !node.isEditable
            val interesting = !isFullScreenContainer && (
                text.isNotEmpty() || desc.isNotEmpty() || node.isEditable ||
                    (includeAll && (node.isClickable || node.isCheckable))
                )

            if (onScreen && interesting && node.isVisibleToUser) {
                val duplicate = out.any { prev ->
                    kotlin.math.abs(prev.bounds.centerX() - rect.centerX()) <= 10 &&
                        kotlin.math.abs(prev.bounds.centerY() - rect.centerY()) <= 10 &&
                        kotlin.math.abs(prev.bounds.width() - rect.width()) <= 16 &&
                        kotlin.math.abs(prev.bounds.height() - rect.height()) <= 16 &&
                        (prev.label == (text.ifEmpty { desc }) || (text.isEmpty() && desc.isEmpty()))
                }
                if (!duplicate) {
                    out.add(
                        SomElement(
                            id = out.size + 1,
                            bounds = Rect(rect),
                            text = text,
                            desc = desc,
                            viewId = id,
                            cls = cls,
                            clickable = node.isClickable || hasClickableAncestor(node),
                            editable = node.isEditable || cls.endsWith("EditText"),
                            scrollable = node.isScrollable,
                            checkable = node.isCheckable,
                            checked = node.isChecked,
                            pkg = pkg,
                        ),
                    )
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (out.size >= maxNodes) break
                val child = node.getChild(i) ?: continue
                try {
                    collectSomElements(child, out, maxNodes, includeAll, screenW, screenH, pkg)
                } finally {
                    safeRecycle(child)
                }
            }
        }

        private fun findMatchingNodes(
            node: AccessibilityNodeInfo,
            queryLower: String,
            exact: Boolean,
            out: MutableList<MatchedNode>,
        ) {
            if (!node.isVisibleToUser) return
            if (node.isPassword) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val tLow = text.lowercase(Locale.ROOT)
            val dLow = desc.lowercase(Locale.ROOT)

            val isExact = (tLow == queryLower && tLow.isNotEmpty()) || (dLow == queryLower && dLow.isNotEmpty())
            val isSub = !exact && ((tLow.contains(queryLower) && tLow.isNotEmpty()) || (dLow.contains(queryLower) && dLow.isNotEmpty()))

            if (isExact || isSub) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 4 && rect.height() > 4) {
                    val label = text.ifEmpty { desc }
                    val copy = AccessibilityNodeInfo.obtain(node)
                    out.add(
                        MatchedNode(
                            node = copy,
                            label = label,
                            bounds = rect,
                            clickable = hasClickableAncestor(node),
                            exactMatch = isExact,
                        ),
                    )
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    findMatchingNodes(child, queryLower, exact, out)
                } finally {
                    safeRecycle(child)
                }
            }
        }

        private fun collectCompactLabels(root: AccessibilityNodeInfo, limit: Int = 40): List<String> {
            val out = mutableListOf<String>()
            fun walk(n: AccessibilityNodeInfo) {
                if (out.size >= limit) return
                val t = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
                if (t.isNotEmpty() && t.length <= 36 && n.isVisibleToUser) out.add(t)
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    try { walk(c) } finally { safeRecycle(c) }
                }
            }
            walk(root)
            return out
        }

        private fun findEditableNode(root: AccessibilityNodeInfo, hintLower: String): AccessibilityNodeInfo? {
            if (hintLower.isEmpty()) {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isEditable && focused.isVisibleToUser) {
                    return focused
                }
                if (focused != null) safeRecycle(focused)
            }

            var fallback: AccessibilityNodeInfo? = null
            fun walk(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (!node.isVisibleToUser) return null
                val cls = node.className?.toString().orEmpty()
                val editable = node.isEditable || cls.endsWith("EditText")
                if (editable) {
                    val text = node.text?.toString().orEmpty().lowercase(Locale.ROOT)
                    val desc = node.contentDescription?.toString().orEmpty().lowercase(Locale.ROOT)
                    val hint = if (Build.VERSION.SDK_INT >= 26) {
                        node.hintText?.toString().orEmpty().lowercase(Locale.ROOT)
                    } else {
                        ""
                    }
                    if (hintLower.isNotEmpty() && (hint.contains(hintLower) || desc.contains(hintLower) || text.contains(hintLower))) {
                        return AccessibilityNodeInfo.obtain(node)
                    }
                    if (fallback == null) {
                        fallback = AccessibilityNodeInfo.obtain(node)
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try {
                        val hit = walk(child)
                        if (hit != null) return hit
                    } finally {
                        safeRecycle(child)
                    }
                }
                return null
            }
            val exact = walk(root)
            if (exact != null) {
                if (fallback != null) safeRecycle(fallback)
                return exact
            }
            return fallback
        }

        private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
            if (node.isClickable) return true
            var cur = node.parent
            var depth = 0
            while (cur != null && depth < 5) {
                val clickable = cur.isClickable
                val next = cur.parent
                safeRecycle(cur)
                if (clickable) {
                    if (next != null) safeRecycle(next)
                    return true
                }
                cur = next
                depth++
            }
            if (cur != null) safeRecycle(cur)
            return false
        }

        @Suppress("DEPRECATION")
        private fun safeRecycle(node: AccessibilityNodeInfo?) {
            try {
                node?.recycle()
            } catch (_: Exception) {
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "RobotAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            foregroundPackage = pkg
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "RobotAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        Log.i(TAG, "RobotAccessibilityService unbound")
        return super.onUnbind(intent)
    }

    private fun currentPackageName(): String {
        val root = activeRoot() ?: return foregroundPackage
        return try {
            root.packageName?.toString().orEmpty().ifBlank { foregroundPackage }
        } finally {
            safeRecycle(root)
        }
    }

    private fun activeRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.let { return it }
        return try {
            windows?.firstOrNull { it.isActive && it.root != null }?.root
                ?: windows?.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }?.root
        } catch (_: Exception) {
            null
        }
    }

    private fun quickScreenSignature(): Int {
        val root = activeRoot() ?: return 0
        return try {
            val labels = collectCompactLabels(root, limit = 25)
            labels.joinToString("|").hashCode()
        } finally {
            safeRecycle(root)
        }
    }

    private fun findLiveNodeAtBounds(target: Rect, preferEditable: Boolean = false): AccessibilityNodeInfo? {
        val root = activeRoot() ?: return null
        val tx = target.centerX()
        val ty = target.centerY()
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.contains(tx, ty) && r.width() > 4 && r.height() > 4) {
                val editableMatch = preferEditable && (n.isEditable || n.className?.toString()?.endsWith("EditText") == true)
                val clickableMatch = !preferEditable && n.isClickable
                val areaDiff = kotlin.math.abs(r.width() - target.width()) + kotlin.math.abs(r.height() - target.height())
                val bonus = when {
                    editableMatch -> -10000
                    clickableMatch -> -2000
                    else -> 0
                }
                val score = areaDiff + bonus
                if (score < bestScore) {
                    safeRecycle(best)
                    best = AccessibilityNodeInfo.obtain(n)
                    bestScore = score
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                try { walk(c) } finally { safeRecycle(c) }
            }
        }
        try {
            walk(root)
        } finally {
            safeRecycle(root)
        }
        return best
    }

    private fun clickNodeOrTap(node: AccessibilityNodeInfo, bounds: Rect, preferGesture: Boolean = false): String {
        try {
            if (!preferGesture) {
                if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return "a11y_click"
                }
                var cur = node.parent
                var depth = 0
                while (cur != null && depth < 6) {
                    val ok = cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val next = cur.parent
                    safeRecycle(cur)
                    if (ok) {
                        if (next != null) safeRecycle(next)
                        return "a11y_parent_click"
                    }
                    cur = next
                    depth++
                }
                if (cur != null) safeRecycle(cur)
            }
        } finally {
            safeRecycle(node)
        }
        val tapped = dispatchStroke(bounds.centerX().toFloat(), bounds.centerY().toFloat(), bounds.centerX().toFloat(), bounds.centerY().toFloat(), 110L)
        check(tapped) { "Click and fallback gesture tap both failed" }
        return "gesture_tap"
    }

    private fun dispatchStroke(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            if (x1 != x2 || y1 != y2) lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        val succeeded = AtomicBoolean(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    succeeded.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    succeeded.set(false)
                    latch.countDown()
                }
            },
            mainHandler,
        )
        if (!dispatched) return false
        latch.await((durationMs + 2500L), TimeUnit.MILLISECONDS)
        return succeeded.get()
    }
}
