package ai.muse.gadgeteverywhere

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** LAN commands run on HTTP workers. Only the main looper touches playback, call state and the OLED. */
internal object DeskReading {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "eddy-reader").apply { isDaemon = true } }
    private val session = ReadingSession()
    private val ids = Regex("[a-zA-Z0-9_.-]{1,72}")
    private val modes = setOf("call", "read", "full", "save", "chat")
    val current get() = session.current

    private fun error(message: String) = JSONObject().put("ok", false).put("error", message)

    private fun result(item: ReadingSession.Item) = JSONObject()
        .put("ok", true).put("id", item.id).put("mode", item.mode).put("state", item.state)
        .put("title", item.title).put("active", item.active).put("error", item.error)
        .put("label", item.label())

    fun status(context: Context): JSONObject = result(current)
        .put("open_tasks", DeskBoardStore.listTasks(context, "open").size)
        .put("new_notices", DeskBoardStore.newNoticeCount(context))
        .put("saved_count", DeskBoardStore.listTasks(context, "saved").size)
        .put("approval_pending", RobotState.approvalPending)
        .put("approval_queued", PcApprovalBroker.pendingQueueCount())
        .put("work_running", MuseWork.rows.count { it.running })
        .put("work_unknown", MuseWork.rows.count { it.stale || it.state == "unknown" })
        .put("report_mode", MuseWork.modeName)
        .put("wake_enabled", WakeWord.enabled(context))
        .put("wake_listening", WakeWord.isListening())
        .put("wake_reason", if (WakeWord.isListening()) "" else WakeWord.pauseReason(context))
        .put("muted", WakeWord.isMuted())
        .put("mute_until", WakeWord.muteUntilEpochMs())
        .put("focus", PomodoroTimer.isFocusDnd())
        .put("quiet", RobotState.isQuietHours())

    fun savedTitles(context: Context): JSONObject {
        val titles = JSONArray()
        DeskBoardStore.listTasks(context, "saved").filter { it.article != null }.forEach {
            titles.put(JSONObject().put("id", it.id).put("title", it.title).put("updated_at", it.updatedAt))
        }
        return JSONObject().put("ok", true).put("items", titles)
    }

    private fun onMain(action: () -> JSONObject): JSONObject {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val job = FutureTask { action() }
        main.post(job)
        return try { job.get(3, TimeUnit.SECONDS) } catch (_: Exception) {
            job.cancel(false)
            error("Điện thoại chưa phản hồi. Kiểm tra trên điện thoại trước khi thử lại.")
        }
    }

    private fun prepare(app: Context, body: JSONObject): JSONObject {
        Startup.ensurePython(app)
        return JSONObject(Python.getInstance().getModule("androidtv.proactive").callAttr(
            "receive_pc_push", body.getString("url"), body.getString("title"), body.getString("content"),
            body.getString("note"), body.getString("mode"), body.getBoolean("selected"),
        ).toString())
    }

    fun receive(
        app: Context,
        body: JSONObject,
        prepareArticle: (Context, JSONObject) -> JSONObject = ::prepare,
    ): JSONObject {
        val id = body.optString("id").trim().ifBlank { UUID.randomUUID().toString() }
        val mode = body.optString("mode", "read").trim().lowercase()
        if (mode == "task") {
            if (!ids.matches(id) || body.opt("id") != id || body.has("saved_id") ||
                body.optString("content").isNotBlank() || body.optBoolean("selected")) {
                return error("Chỉ gửi link và yêu cầu cho Muse.")
            }
            val urls = if (body.has("urls")) {
                val values = body.optJSONArray("urls") ?: return error("Danh sách không hợp lệ.")
                if (body.has("url") || values.length() !in 2..10) return error("Dán từ 2 đến 10 link.")
                List(values.length()) { values.opt(it) as? String ?: return error("Thiếu link.") }
            } else listOf(body.opt("url") as? String ?: return error("Thiếu link."))
            val note = body.opt("note") as? String ?: return error("Thiếu yêu cầu.")
            return onMain { MuseWork.delegateLinks(id, urls, note.trim()) }
        }
        if (!ids.matches(id) || mode !in modes) return error("Mã bài hoặc chế độ không hợp lệ.")
        val saved = if (body.has("saved_id")) {
            if (mode !in setOf("read", "full", "call")) return error("Chọn chế độ nghe bài.")
            DeskBoardStore.listTasks(app, "saved").singleOrNull {
                it.article != null && it.id == body.optString("saved_id") && it.updatedAt == body.optLong("saved_at", -1L)
            } ?: return error("Bài đã thay đổi. Mở lại danh sách Đọc sau.")
        } else null
        val url = saved?.article?.url ?: body.optString("url").trim()
        val content = saved?.detail ?: body.optString("content").trim()
        val note = saved?.article?.note ?: body.optString("note").trim()
        val selected = saved?.article?.selected ?: body.optBoolean("selected", false)
        if (url.length > 1024 || content.length > 7000 || note.length > 400) {
            return error("Nội dung dài quá. Anh chọn đoạn tối đa 7.000 ký tự nhé.")
        }
        if (content.isBlank() && (url.isBlank() || selected)) return error("Chưa có nội dung.")
        val title = (saved?.title ?: body.optString("title").trim()).ifBlank { content.lineSequence().first().take(100) }
            .ifBlank { url.removePrefix("https://").removePrefix("http://") }.ifBlank { "Bài từ máy tính" }.take(180)
        val normalized = JSONObject().put("url", url).put("title", title).put("content", content)
            .put("note", note).put("selected", selected).put("mode", mode)
        if (mode == "save") {
            val article = DeskBoardStore.Article(url, note, selected)
            return try {
                val saved = DeskBoardStore.upsertTask(app, title, content, "todo", "pc", "pc_$id", article)
                    ?: return error("Chưa lưu được bài. Anh đánh dấu xong một việc hoặc kiểm tra dung lượng điện thoại nhé.")
                JSONObject().put("ok", true).put("accepted", true).put("mode", mode)
                    .put("id", id).put("task_id", saved.id).put("state", "saved")
            } catch (_: IllegalStateException) {
                error("Chưa lưu được bài. Kiểm tra mã bài và dung lượng trên điện thoại.")
            }
        }
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toString().toByteArray()).toList()
        return onMain {
            session.find(id)?.let {
                if (it.fingerprint != fingerprint) return@onMain error("Mã này đã dùng cho bài khác.")
                return@onMain result(it).put("accepted", true).put("duplicate", true)
            }
            if (DeviceBridge.current?.connection?.optString("state") != "connected") {
                return@onMain error("Muse chưa kết nối. Anh có thể lưu để đọc sau.")
            }
            if (CallSession.isActive() || RobotState.approvalPending) {
                return@onMain error("Điện thoại đang gọi hoặc chờ duyệt. Anh có thể lưu bài trước.")
            }
            if (session.begin(id, mode, title, fingerprint) != "accepted") {
                return@onMain error("Đang xử lý bài trước. Anh có thể dừng bài đó hoặc lưu bài mới.")
            }
            if (mode != "chat") {
                RobotState.wakeScreen(app, 12_000L)
                if (GadgetApplication.visibleActivity.get() !is RobotFaceActivity) RobotState.openRobotFace(app)
                RobotState.setFace(RobotState.Mood.THINKING)
            }
            RobotState.touchActivity()
            worker.execute {
                if (current.id != id || current.state != "preparing") return@execute
                val response = try {
                    prepareArticle(app, normalized)
                } catch (_: Exception) { JSONObject() }
                main.post { prepared(app, id, response) }
            }
            main.postDelayed({
                if (current.id == id && current.state == "preparing") {
                    fail(id, "Chờ quá lâu. Kiểm tra kết nối Muse rồi gửi lại.")
                    DeviceBridge.current?.media?.controlReading("stop")
                }
            }, 55_000L)
            result(current).put("accepted", true)
        }
    }

    private fun prepared(app: Context, id: String, response: JSONObject) {
        val path = response.optString("path")
        if (current.id != id || current.state != "preparing") {
            if (path.isNotEmpty()) File(path).delete()
            return
        }
        val summary = response.optString("summary").trim()
        if (!response.optBoolean("ok")) {
            val message = if (summary.isNotBlank()) "Chưa có âm thanh. $summary" else "Muse chưa trả lời. Kiểm tra kết nối rồi gửi lại."
            fail(id, message)
            return
        }
        if (current.mode == "chat") {
            session.transition(id, "sent")
            RobotState.touchActivity()
            return
        }
        if (RobotState.approvalPending) {
            main.postDelayed({ prepared(app, id, response) }, 500L)
            return
        }
        val media = DeviceBridge.current?.media
        if (media == null || CallSession.isActive() || path.isEmpty()) {
            if (path.isNotEmpty()) File(path).delete()
            fail(id, "Chưa thể phát bài. Hãy thử lại khi điện thoại rảnh.")
            return
        }
        media.playVoiceClip(path, onState = { state ->
            if (state == "error") {
                fail(id, "Không phát được âm thanh. Anh thử gửi lại nhé.")
            } else if (state == "completed" && current.mode == "call" && session.transition(id, "handoff")) {
                RobotState.setFace(RobotState.Mood.HAPPY)
                RobotState.touchActivity()
                main.postDelayed({
                    if (current.id != id || current.state != "handoff") return@postDelayed
                    val ready = RobotState.proactiveAutoCallEnabled(app) &&
                        !app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked &&
                        !RobotState.approvalPending && !CallSession.isActive() &&
                        CallSession.permissionCheck(app) && DeviceBridge.current?.media === media &&
                        DeviceBridge.current?.connection?.optString("state") == "connected"
                    if (ready && CallSession.start(app, video = false)) {
                        session.transition(id, "completed")
                        RobotState.setFace(RobotState.Mood.IDLE)
                        RobotState.touchActivity()
                    } else {
                        fail(id, "Đã đọc xong. Chạm Gọi hoặc bật Tự mở mic trong tab Robot.")
                    }
                }, 1500L)
            } else if (session.transition(id, state)) {
                when (state) {
                    "playing" -> {
                        if (RobotState.approvalPending) pauseForApproval()
                        else RobotState.setFace(RobotState.Mood.SPEAKING)
                    }
                    "paused" -> RobotState.setFace(RobotState.Mood.IDLE)
                    "completed" -> RobotState.setFace(RobotState.Mood.HAPPY, "Đã đọc xong · ${current.title}", 4500L)
                    "stopped" -> RobotState.setFace(RobotState.Mood.IDLE)
                }
                RobotState.touchActivity()
            }
        })
    }

    private fun fail(id: String, message: String) {
        if (session.transition(id, "error", message)) {
            RobotState.setFace(RobotState.Mood.IDLE, message, 12_000L)
            RobotState.touchActivity()
        }
    }

    fun control(id: String, action: String): JSONObject = onMain {
        if (action in setOf("read_result", "read_full", "skip_audio", "cancel_waiting", "sync_result")) return@onMain MuseWork.linkControl(id, action)
        val item = current
        if (item.id != id || !item.active) return@onMain error("Bài này đã dừng hoặc đã thay đổi.")
        val media = DeviceBridge.current?.media
        if (item.mode == "chat") return@onMain error("Đã gửi vào chat, không thể thu hồi từ đây.")
        if (action == "stop") {
            session.transition(id, "stopped")
            media?.controlReading("stop")
            RobotState.setFace(RobotState.Mood.IDLE)
            RobotState.touchActivity()
        } else {
            if (RobotState.approvalPending || CallSession.isActive()) return@onMain error("Điện thoại đang bận.")
            val valid = when (action) {
                "pause" -> item.state == "playing"
                "resume" -> item.state == "paused"
                "replay" -> item.state == "playing" || item.state == "paused"
                else -> false
            }
            if (!valid || media?.controlReading(action) != true) return@onMain error("Bài chưa sẵn sàng.")
        }
        result(current)
    }

    fun pauseForApproval() {
        when (current.state) {
            "playing" -> DeviceBridge.current?.media?.controlReading("pause")
            "handoff" -> stopIfActive()
        }
    }

    fun stopIfActive() {
        val item = current
        if (item.active) control(item.id, "stop")
    }
}

internal fun ReadingSession.Item.label(): String = when (state) {
    "preparing" -> if (mode == "chat") "Đang gửi vào chat" else "Đang chuẩn bị bài"
    "playing" -> if (mode == "call") "Đang đọc · sau đó mở mic" else "Đang đọc"
    "paused" -> if (mode == "call") "Đã tạm dừng · đọc xong sẽ mở mic" else "Đã tạm dừng"
    "handoff" -> "Sắp mở mic · chọn Dừng để hủy"
    "completed" -> "Đã đọc xong"
    "stopped" -> "Đã dừng"
    "sent" -> "Đã gửi vào chat"
    "error" -> "Chưa đọc được"
    else -> "Sẵn sàng"
}
