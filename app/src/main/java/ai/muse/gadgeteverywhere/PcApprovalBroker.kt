package ai.muse.gadgeteverywhere

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Cầu nối duyệt lệnh giữa extension Chrome trên máy tính và Eddy trên Pixel 4.
 *
 * Extension gửi yêu cầu qua DeskPushServer (/approval/request). Pixel hiện thẻ duyệt trên
 * màn hình OLED, đọc câu hỏi bằng tiếng Việt, rồi chờ anh bấm Duyệt / Từ chối ngay trên Pixel.
 * Quyết định chỉ được trả về extension sau khi anh bấm; extension mới là bên bấm nút trên muse.ai.
 * Không bao giờ có tuỳ chọn "Luôn cho phép": chỉ duyệt một lần hoặc từ chối.
 */
object PcApprovalBroker {
    private const val TAG = "PcApproval"
    private const val MAX_PENDING = 8
    private const val MAX_REQUESTS = 60
    private const val DEFAULT_TIMEOUT_MS = 30_000L
    private const val MIN_TIMEOUT_MS = 8_000L
    private const val MAX_TIMEOUT_MS = 120_000L
    private val ID_RE = Regex("^[A-Za-z0-9._-]{1,80}$")
    private val WS_RE = Regex("\\s+")

    private class Request(
        val id: String,
        val summary: String,
        val destructive: Boolean,
        val prompt: String,
        val silent: Boolean,
        val createdAt: Long,
        val expiresAt: Long,
    ) {
        @Volatile var status: String = "pending"
        @Volatile var decidedAt: Long = 0L
        @Volatile var pcApplied: Boolean? = null
        @Volatile var pcDetail: String = ""
    }

    private val lock = Object()
    private val requests = LinkedHashMap<String, Request>()
    private val queue = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())
    private var activeId: String? = null

    private fun clean(raw: String, max: Int): String =
        raw.replace(WS_RE, " ").trim().take(max)

    private fun err(error: String, status: String = "error"): JSONObject =
        JSONObject().put("ok", false).put("status", status).put("error", error)

    private fun statusJson(req: Request): JSONObject = JSONObject()
        .put("ok", true)
        .put("id", req.id)
        .put("status", req.status)
        .put("destructive", req.destructive)
        .put("created_at", req.createdAt)
        .put("expires_at", req.expiresAt)
        .put("decided_at", req.decidedAt)
        .put("queued_count", pendingQueueCount())
        .apply {
            req.pcApplied?.let { put("applied", it) }
            if (req.pcDetail.isNotEmpty()) put("pc_detail", req.pcDetail)
        }

    fun pendingQueueCount(): Int = synchronized(lock) {
        val now = System.currentTimeMillis()
        requests.values.count { it.status == "pending" && it.expiresAt > now && it.id != activeId }
    }

    /** Chrome reports whether the click actually succeeded inside the Muse tab after Pixel decided. */
    fun reportOutcome(body: JSONObject): JSONObject {
        val id = body.optString("id", "").trim()
        if (!ID_RE.matches(id)) return err("bad-id", "unknown")
        val applied = body.optBoolean("applied", false)
        val detail = clean(body.optString("detail", ""), 140)
        val req: Request
        val decidedStatus: String
        synchronized(lock) {
            val found = requests[id] ?: return err("unknown-id", "unknown")
            if (found.status !in setOf("approved", "denied")) {
                return err("not-decided", found.status)
            }
            found.pcApplied = applied
            found.pcDetail = detail
            decidedStatus = found.status
            req = found
            Log.i(TAG, "Approval $id Chrome ACK applied=$applied status=$decidedStatus")
        }
        main.post {
            if (!RobotState.approvalPending && !CallSession.isLive()) {
                val message = when {
                    applied && decidedStatus == "approved" -> "✓ Chrome đã bấm duyệt trong Muse"
                    applied && decidedStatus == "denied" -> "✓ Chrome đã bấm từ chối trong Muse"
                    detail.isNotEmpty() -> "⚠️ PC chưa bấm được · $detail"
                    else -> "⚠️ Thẻ trên PC đã đổi — kiểm tra trong Muse"
                }
                val mood = if (applied) RobotState.Mood.HAPPY else RobotState.Mood.IDLE
                RobotState.setFace(mood, message, ttlMs = if (applied) 4500L else 10_000L)
            }
        }
        return statusJson(req)
    }

    private fun pruneLocked(now: Long) {
        val it = requests.entries.iterator()
        while (it.hasNext()) {
            val req = it.next().value
            if (req.status != "pending" && now - req.decidedAt > 120_000L) it.remove()
        }
        while (requests.size > MAX_REQUESTS) {
            val oldest = requests.entries.firstOrNull { it.value.status != "pending" } ?: break
            requests.remove(oldest.key)
        }
    }

    /** Gọi từ HTTP worker: xếp hàng yêu cầu mới. Cùng id đang chờ → trả lại trạng thái cũ (không đọc lại). */
    fun request(body: JSONObject): JSONObject {
        val id = body.optString("id", "").trim()
        if (!ID_RE.matches(id)) return err("bad-id")
        val summary = clean(body.optString("summary", ""), 301)
        if (summary.isEmpty() || summary.length > 300 || DeskPolicy.noDecisionNeeded(summary) || DeskPolicy.reviewInMuse(summary)) {
            return err("Anh kiểm tra trực tiếp thẻ này trong Muse nhé.")
        }
        val destructive = body.optBoolean("destructive", false)
        val silent = body.optBoolean("silent", false)
        val prompt = clean(body.optString("prompt", ""), 700).ifBlank {
            if (destructive) {
                "Cảnh báo, máy tính xin duyệt lệnh xoá: $summary. Anh bấm Duyệt hoặc Từ chối trên màn hình nhé."
            } else {
                "Máy tính xin duyệt: $summary. Anh bấm Duyệt hoặc Từ chối trên màn hình nhé."
            }
        }
        val timeoutMs = body.optLong("timeout_ms", DEFAULT_TIMEOUT_MS)
            .coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val now = System.currentTimeMillis()
        val out: JSONObject
        synchronized(lock) {
            pruneLocked(now)
            val existing = requests[id]
            if (existing != null) {
                if (existing.summary != summary || existing.destructive != destructive || existing.prompt != prompt || existing.silent != silent) {
                    return err("id-conflict")
                }
                if (existing.status == "pending" && existing.expiresAt <= now && markTimeoutLocked(existing, now)) {
                    main.post { clearUiIfShowing(id); showNext() }
                }
                return statusJson(existing).put("duplicate", true)
            }
            if (requests.values.count { it.status == "pending" } >= MAX_PENDING) return err("too-many-pending")
            val req = Request(id, summary, destructive, prompt, silent, now, now + timeoutMs)
            requests[id] = req
            queue.addLast(id)
            out = statusJson(req).put("queued", activeId != null)
            Log.i(TAG, "Queued approval $id destructive=$destructive timeout=${timeoutMs}ms active=$activeId queue=${queue.size}")
        }
        showNext()
        return out
    }

    /**
     * Gọi từ HTTP worker: trả trạng thái hiện tại; nếu còn pending thì giữ kết nối tối đa [waitSeconds]
     * giây để extension nhận quyết định ngay khi anh bấm trên Pixel (long-poll).
     */
    fun status(id: String, waitSeconds: Int): JSONObject {
        if (!ID_RE.matches(id)) return err("bad-id", "unknown")
        val waitMs = waitSeconds.coerceIn(0, 25) * 1000L
        val deadline = System.currentTimeMillis() + waitMs
        synchronized(lock) {
            val req = requests[id] ?: return err("unknown-id", "unknown")
            while (req.status == "pending") {
                val now = System.currentTimeMillis()
                if (req.expiresAt <= now) {
                    val wasActive = markTimeoutLocked(req, now)
                    val clearUi = wasActive
                    main.post {
                        if (clearUi) clearUiIfShowing(id)
                        main.postDelayed({ showNext() }, if (clearUi) 250L else 50L)
                    }
                    break
                }
                val remaining = deadline - now
                if (remaining <= 0) break
                val waitFor = minOf(remaining, req.expiresAt - now, 1000L).coerceAtLeast(1L)
                try {
                    lock.wait(waitFor)
                } catch (_: InterruptedException) {
                    break
                }
            }
            return statusJson(req).put("queued", req.status == "pending" && activeId != null && activeId != id)
        }
    }

    /** Gọi từ HTTP worker: huỷ một yêu cầu đang chờ (vd. tab đã đóng / thẻ đã tự xử lý). */
    fun cancel(id: String): JSONObject {
        if (!ID_RE.matches(id)) return err("bad-id", "unknown")
        return resolve(id, "cancelled", showConfirmation = false)
    }

    /** Gọi từ RobotFaceActivity (main thread) khi anh bấm Duyệt / Từ chối trên OLED. */
    fun resolveFromPixel(id: String, approve: Boolean): JSONObject {
        if (!ID_RE.matches(id)) return err("bad-id", "unknown")
        return resolve(id, if (approve) "approved" else "denied", showConfirmation = true)
    }

    /**
     * Gọi khi UI duyệt của máy tính bị đóng/ghi đè từ phía Pixel (bấm Đóng, đổi biểu cảm, thẻ khác
     * thay thế...). Nếu yêu cầu vẫn đang chờ thì chuyển thành cancelled để extension không chờ mãi.
     */
    fun isActive(id: String): Boolean = synchronized(lock) {
        val request = requests[id] ?: return false
        activeId == id && request.status == "pending" && request.expiresAt > System.currentTimeMillis()
    }

    fun onUiDismissed(id: String) {
        if (!ID_RE.matches(id)) return
        var changed = false
        synchronized(lock) {
            val req = requests[id] ?: return
            if (req.status != "pending") return
            req.status = "cancelled"
            req.decidedAt = System.currentTimeMillis()
            if (activeId == id) activeId = null
            queue.remove(id)
            lock.notifyAll()
            changed = true
            Log.i(TAG, "Approval $id dismissed on phone UI")
        }
        if (changed) main.postDelayed({ showNext() }, 150L)
    }

    private fun markTimeoutLocked(req: Request, now: Long): Boolean {
        if (req.status != "pending") return false
        req.status = "timeout"
        req.decidedAt = now
        queue.remove(req.id)
        val wasActive = activeId == req.id
        if (wasActive) activeId = null
        lock.notifyAll()
        Log.i(TAG, "Approval timed out: ${req.id} (active=$wasActive)")
        return wasActive
    }

    private fun resolve(id: String, newStatus: String, showConfirmation: Boolean): JSONObject {
        val req: Request
        synchronized(lock) {
            val found = requests[id] ?: return err("unknown-id", "unknown")
            val now = System.currentTimeMillis()
            if (found.status == "pending" && found.expiresAt <= now && markTimeoutLocked(found, now)) {
                main.post { clearUiIfShowing(id); showNext() }
            }
            if (showConfirmation && !DeskPolicy.canDecide(id, activeId, RobotState.approvalPcId, found.status, now, found.expiresAt)) {
                return err("Yêu cầu đã đổi hoặc hết hạn", found.status)
            }
            if (found.status != "pending") return statusJson(found)
            found.status = newStatus
            found.decidedAt = now
            if (activeId == id) activeId = null
            queue.remove(id)
            req = found
            lock.notifyAll()
            Log.i(TAG, "Approval $id -> $newStatus (pixelUi=$showConfirmation)")
        }
        if (showConfirmation) {
            val msg = when (newStatus) {
                "approved" -> "Đã duyệt trên điện thoại — chờ máy tính thực hiện"
                "denied" -> "Đã từ chối trên điện thoại"
                else -> "Đã huỷ hỏi duyệt"
            }
            val mood = if (newStatus == "approved") RobotState.Mood.HAPPY else RobotState.Mood.IDLE
            clearUiIfShowing(id)
            RobotState.setFace(mood, msg, ttlMs = 4500L)
            main.postDelayed({ showNext() }, 900L)
        } else {
            main.post {
                clearUiIfShowing(id)
                main.postDelayed({ showNext() }, 150L)
            }
        }
        return statusJson(req)
    }

    private fun clearUiIfShowing(id: String) {
        if (RobotState.approvalPending && RobotState.approvalPcId == id) {
            RobotState.clearBanner()
        }
    }

    private fun showNext() {
        val next: Request
        synchronized(lock) {
            if (activeId != null) return
            val now = System.currentTimeMillis()
            var chosen: Request? = null
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                val req = requests[id] ?: continue
                if (req.status != "pending") continue
                if (req.expiresAt <= now) {
                    req.status = "timeout"
                    req.decidedAt = now
                    lock.notifyAll()
                    Log.i(TAG, "Approval expired in queue: $id")
                    continue
                }
                activeId = id
                chosen = req
                break
            }
            next = chosen ?: return
        }
        val id = next.id
        main.post {
            val stillActive = synchronized(lock) { activeId == id && requests[id]?.status == "pending" }
            if (!stillActive) return@post
            RobotState.showApproval(
                context = GadgetApplication.app,
                title = if (next.destructive) "MÁY TÍNH XIN DUYỆT LỆNH XOÁ" else "MÁY TÍNH XIN DUYỆT",
                text = next.summary,
                pcId = id,
                expiresAt = next.expiresAt,
            )
            if (!next.silent) RobotState.speakApprovalPrompt(id, next.prompt)
        }
        val delayMs = (next.expiresAt - System.currentTimeMillis()).coerceAtLeast(100L)
        main.postDelayed(timeoutRunnable(id), delayMs)
    }

    private fun timeoutRunnable(id: String) = Runnable {
        var changed = false
        synchronized(lock) {
            val req = requests[id]
            if (req != null && req.status == "pending" && activeId == id) {
                req.status = "timeout"
                req.decidedAt = System.currentTimeMillis()
                queue.remove(id)
                activeId = null
                changed = true
                lock.notifyAll()
                Log.i(TAG, "Approval timed out: $id")
            }
        }
        if (changed) {
            main.post {
                clearUiIfShowing(id)
                main.postDelayed({ showNext() }, 250L)
            }
        }
    }
}
