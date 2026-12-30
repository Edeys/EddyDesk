package ai.muse.gadgeteverywhere

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Persistent on-device Work Follow-Up & Automation Tracker for Pixel 4 Desk Robot.
 * Stored as JSON in `filesDir/desk_board.json`; updated automatically by:
 *   - Muse approvals & proactive chat replies
 *   - Cloud commands `desk.task_upsert`, `desk.automation_upsert`, `robot.announce`
 *   - Manual user entries right on the `Công việc` & `Automation` tabs
 */
object DeskBoardStore {
    private const val TAG = "DeskBoard"
    private const val FILE_NAME = "desk_board.json"
    private const val MAX_TASKS = 100   // Per list. Incoming alerts cannot evict work or saved articles.
    private const val MAX_AUTOMATIONS = 40

    data class Article(val url: String, val note: String, val selected: Boolean)

    data class TaskItem(
        val id: String,
        val title: String,
        val detail: String,
        val status: String, // pending_approval | in_progress | todo | done
        val source: String, // approval | eddy | user | announce
        val updatedAt: Long,
        val article: Article? = null,
    ) {
        fun displayDetail() = listOfNotNull(article?.url, article?.note, detail)
            .filter { it.isNotBlank() }.joinToString("\n\n")
    }

    data class AutoItem(
        val id: String,
        val name: String,
        val schedule: String,
        val description: String,
        val enabled: Boolean,
        val lastResult: String,
        val updatedAt: Long,
    )

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private var loaded = false
    private var readFailed = false
    private var lastNoticeView = 0L
    private val tasks = mutableListOf<TaskItem>()
    private val automations = mutableListOf<AutoItem>()

    fun observe(listener: () -> Unit) {
        observers.add(listener)
    }

    fun unobserve(listener: () -> Unit) {
        observers.remove(listener)
    }

    private fun notifyChanged() {
        main.post { observers.forEach { it() } }
    }

    private fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val f = file(context)
        if (!f.isFile) return
        try {
            val root = JSONObject(f.readText())
            val tArr = root.optJSONArray("tasks") ?: JSONArray()
            for (i in 0 until tArr.length()) {
                val o = tArr.optJSONObject(i) ?: continue
                tasks.add(
                    TaskItem(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                        title = o.optString("title"),
                        detail = o.optString("detail"),
                        status = o.optString("status", "todo"),
                        source = o.optString("source", "user"),
                        article = o.optJSONObject("article")?.let {
                            Article(it.optString("url"), it.optString("note"), it.optBoolean("selected"))
                        },
                        updatedAt = o.optLong("updated_at", System.currentTimeMillis()),
                    ),
                )
            }
            // Rows imported from earlier versions are history, not newly arrived notifications.
            lastNoticeView = root.optLong("notices_seen_through",
                tasks.filter(DeskPolicy::isNotice).maxOfOrNull { it.updatedAt } ?: 0L)
            val aArr = root.optJSONArray("automations") ?: JSONArray()
            for (i in 0 until aArr.length()) {
                val o = aArr.optJSONObject(i) ?: continue
                automations.add(
                    AutoItem(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                        name = o.optString("name"),
                        schedule = o.optString("schedule"),
                        description = o.optString("description"),
                        enabled = o.optBoolean("enabled", true),
                        lastResult = o.optString("last_result"),
                        updatedAt = o.optLong("updated_at", System.currentTimeMillis()),
                    ),
                )
            }
        } catch (e: Exception) {
            readFailed = true
            Log.w(TAG, "Failed to read desk_board.json: ${e.javaClass.simpleName}")
        }
    }

    private fun saveLocked(context: Context): Boolean {
        if (readFailed) return false // Preserve the original file if it could not be parsed.
        return try {
            val tArr = JSONArray()
            tasks.forEach { t ->
                tArr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("title", t.title)
                        .put("detail", t.detail)
                        .put("article", t.article?.let {
                            JSONObject().put("url", it.url).put("note", it.note).put("selected", it.selected)
                        })
                        .put("status", t.status)
                        .put("source", t.source)
                        .put("updated_at", t.updatedAt),
                )
            }
            val aArr = JSONArray()
            automations.take(MAX_AUTOMATIONS).forEach { a ->
                aArr.put(
                    JSONObject()
                        .put("id", a.id)
                        .put("name", a.name)
                        .put("schedule", a.schedule)
                        .put("description", a.description)
                        .put("enabled", a.enabled)
                        .put("last_result", a.lastResult)
                        .put("updated_at", a.updatedAt),
                )
            }
            val root = JSONObject().put("tasks", tArr).put("automations", aArr)
                .put("notices_seen_through", lastNoticeView)
            val target = file(context)
            val tmp = File(target.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(root.toString())
            val saved = tmp.renameTo(target)
            if (!saved) tmp.delete()
            saved
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save desk_board.json: ${e.javaClass.simpleName}")
            false
        }
    }

    fun listTasks(context: Context, statusFilter: String = ""): List<TaskItem> = synchronized(lock) {
        ensureLoaded(context)
        val filter = statusFilter.trim().lowercase()
        val list = DeskPolicy.filter(tasks, filter)
        if (filter == "notices") return@synchronized list
        list.sortedWith(
            compareBy<TaskItem> {
                when (it.status) {
                    "pending_approval" -> 0
                    "in_progress" -> 1
                    "todo" -> 2
                    else -> 3
                }
            }.thenByDescending { it.updatedAt },
        )
    }

    fun newNoticeCount(context: Context): Int = synchronized(lock) {
        ensureLoaded(context)
        tasks.count { DeskPolicy.isNotice(it) && it.updatedAt > lastNoticeView }
    }

    /** Only acknowledge the list that opened, not a later alert while the screen was rendering. */
    fun openedNotices(context: Context, through: Long) {
        synchronized(lock) {
            ensureLoaded(context)
            if (through <= lastNoticeView) return
            val previous = lastNoticeView
            lastNoticeView = through
            if (!saveLocked(context)) {
                lastNoticeView = previous
                return
            }
        }
        notifyChanged()
    }

    private fun putTaskLocked(context: Context, index: Int, item: TaskItem): Boolean {
        val proposed = tasks.toMutableList()
        if (index >= 0) proposed[index] = item else proposed.add(0, item)
        val kept = DeskPolicy.retain(proposed, MAX_TASKS) ?: return false
        if (item !in kept) return false
        val before = tasks.toList()
        tasks.clear()
        tasks.addAll(kept)
        if (saveLocked(context)) return true
        tasks.clear()
        tasks.addAll(before)
        return false
    }

    fun upsertTask(
        context: Context,
        title: String,
        detail: String = "",
        status: String = "todo",
        source: String = "eddy",
        id: String? = null,
        article: Article? = null,
    ): TaskItem? {
        val cleanTitle = title.trim().take(180)
        require(cleanTitle.isNotEmpty()) { "title is required" }
        val cleanStatus = when (status.trim().lowercase()) {
            "pending_approval", "approval", "waiting" -> "pending_approval"
            "in_progress", "doing", "working", "running" -> "in_progress"
            "done", "completed", "resolved" -> "done"
            else -> "todo"
        }
        val cleanDetail = detail.trim().take(if (source == "pc") 8600 else 500)
        val now = System.currentTimeMillis()
        val item = synchronized(lock) {
            ensureLoaded(context)
            val key = id?.trim()?.take(80).orEmpty()
            val idx = if (key.isNotEmpty()) {
                tasks.indexOfFirst { it.id == key }
            } else {
                tasks.indexOfFirst { it.source == source && it.title.equals(cleanTitle, ignoreCase = true) && it.status != "done" }
            }
            val finalId = if (idx >= 0) tasks[idx].id else key.ifEmpty { "t_${UUID.randomUUID().toString().take(8)}" }
            val previous = tasks.getOrNull(idx)
            if (previous?.article != null) {
                check(article != null && previous.article == article && previous.title == cleanTitle && previous.detail == cleanDetail) {
                    "Mã này đã dùng cho bài khác."
                }
                return previous // Retrying a save must not reopen a previously completed task.
            }
            check(article == null || previous == null) { "Mã này đã dùng cho việc khác." }
            val created = TaskItem(
                id = finalId,
                title = cleanTitle,
                detail = if (cleanDetail.isNotEmpty()) cleanDetail else if (idx >= 0) tasks[idx].detail else "",
                status = cleanStatus,
                source = source,
                article = article,
                updatedAt = now,
            )
            // A second delivery of a notification must not undo "Giữ làm việc".
            if (previous?.source == "user" && DeskPolicy.isNotice(created)) return previous
            if (!putTaskLocked(context, idx, created)) return null
            created
        }
        notifyChanged()
        return item
    }

    fun setTaskStatus(context: Context, id: String, status: String): Boolean {
        val ok = synchronized(lock) {
            ensureLoaded(context)
            val idx = tasks.indexOfFirst { it.id == id }
            if (idx < 0) return@synchronized false
            val cur = tasks[idx]
            tasks[idx] = cur.copy(status = status, updatedAt = System.currentTimeMillis())
            saveLocked(context).also { if (!it) tasks[idx] = cur }
        }
        if (ok) notifyChanged()
        return ok
    }

    /** Promote one notification without confusing it with other items having the same title. */
    fun keepAsTask(context: Context, id: String): Boolean {
        synchronized(lock) {
            ensureLoaded(context)
            val index = tasks.indexOfFirst { it.id == id && DeskPolicy.isNotice(it) }
            if (index < 0) return false
            val promoted = tasks[index].copy(source = "user", status = "todo", updatedAt = System.currentTimeMillis())
            if (!putTaskLocked(context, index, promoted)) return false
        }
        notifyChanged()
        return true
    }

    fun deleteTask(context: Context, id: String): Boolean {
        val ok = synchronized(lock) {
            ensureLoaded(context)
            val index = tasks.indexOfFirst { it.id == id }
            if (index < 0) return@synchronized false
            val previous = tasks.removeAt(index)
            saveLocked(context).also { if (!it) tasks.add(index, previous) }
        }
        if (ok) notifyChanged()
        return ok
    }

    fun listAutomations(context: Context): List<AutoItem> = synchronized(lock) {
        ensureLoaded(context)
        automations.sortedWith(compareByDescending<AutoItem> { it.enabled }.thenByDescending { it.updatedAt })
    }

    fun upsertAutomation(
        context: Context,
        name: String,
        schedule: String = "",
        description: String = "",
        enabled: Boolean = true,
        lastResult: String = "",
        id: String? = null,
    ): AutoItem {
        val cleanName = name.trim().take(140)
        require(cleanName.isNotEmpty()) { "name is required" }
        val now = System.currentTimeMillis()
        val item = synchronized(lock) {
            ensureLoaded(context)
            val key = id?.trim()?.take(80).orEmpty()
            val idx = if (key.isNotEmpty()) {
                automations.indexOfFirst { it.id == key }
            } else {
                automations.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
            }
            val finalId = if (idx >= 0) automations[idx].id else key.ifEmpty { "a_${UUID.randomUUID().toString().take(8)}" }
            val created = AutoItem(
                id = finalId,
                name = cleanName,
                schedule = schedule.trim().ifBlank { if (idx >= 0) automations[idx].schedule else "Theo sự kiện / lịch Eddy" }.take(120),
                description = description.trim().ifBlank { if (idx >= 0) automations[idx].description else "" }.take(400),
                enabled = enabled,
                lastResult = lastResult.trim().ifBlank { if (idx >= 0) automations[idx].lastResult else "" }.take(200),
                updatedAt = now,
            )
            if (idx >= 0) automations[idx] = created else automations.add(0, created)
            while (automations.size > MAX_AUTOMATIONS) automations.removeAt(automations.lastIndex)
            saveLocked(context)
            created
        }
        notifyChanged()
        return item
    }

    fun toggleAutomation(context: Context, id: String): Boolean {
        val ok = synchronized(lock) {
            ensureLoaded(context)
            val idx = automations.indexOfFirst { it.id == id }
            if (idx < 0) return@synchronized false
            val cur = automations[idx]
            automations[idx] = cur.copy(enabled = !cur.enabled, updatedAt = System.currentTimeMillis())
            saveLocked(context)
            true
        }
        if (ok) notifyChanged()
        return ok
    }

    fun deleteAutomation(context: Context, id: String): Boolean {
        val ok = synchronized(lock) {
            ensureLoaded(context)
            val removed = automations.removeAll { it.id == id }
            if (removed) saveLocked(context)
            removed
        }
        if (ok) notifyChanged()
        return ok
    }

    fun tasksToJson(context: Context, statusFilter: String = ""): JSONObject {
        val arr = JSONArray()
        listTasks(context, statusFilter).filter(DeskPolicy::canShare).forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("detail", t.detail)
                    .put("status", t.status)
                    .put("source", t.source)
                    .put("updated_at_ms", t.updatedAt),
            )
        }
        return JSONObject().put("count", arr.length()).put("tasks", arr)
    }

    fun automationsToJson(context: Context): JSONObject {
        val arr = JSONArray()
        listAutomations(context).forEach { a ->
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("name", a.name)
                    .put("schedule", a.schedule)
                    .put("description", a.description)
                    .put("enabled", a.enabled)
                    .put("last_result", a.lastResult)
                    .put("updated_at_ms", a.updatedAt),
            )
        }
        return JSONObject().put("count", arr.length()).put("automations", arr)
    }
}
