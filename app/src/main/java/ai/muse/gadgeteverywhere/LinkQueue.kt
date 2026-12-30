package ai.muse.gadgeteverywhere

/** One phone owns the order across all paired browsers. Only the main looper calls this queue. */
internal class LinkQueue {
    interface Driver {
        fun online(): Boolean = true
        fun available(): Boolean
        fun send(id: String, prompt: String)
        fun waiting(id: String): Boolean
        fun text(id: String): String
        fun brief(id: String, text: String): String = text
        fun skipped(id: String): Boolean = false
        fun quietReason(): String
        fun busyReason(): String
        fun speak(text: String): String
        fun progress(ticket: String): String
        fun stop(ticket: String)
        fun status(id: String, label: String)
    }

    private class Entry(val id: String, var prompt: String?, val full: Boolean) {
        var since = -1L
        var ticket = ""
        var attempts = 0
        var retryAt = 0L
    }
    private val entries = linkedMapOf<String, Entry>()
    val size get() = entries.size
    val currentId get() = entries.keys.firstOrNull()
    fun ids() = entries.keys.toSet()
    val reading get() = entries.values.firstOrNull()?.ticket?.isNotEmpty() == true
    fun contains(id: String) = entries.containsKey(id)
    fun add(id: String, prompt: String?, full: Boolean = false) { entries.getOrPut(id) { Entry(id, prompt, full) } }
    fun skipAudio(id: String, driver: Driver) {
        val entry = entries[id] ?: return
        if (entry.prompt != null || driver.waiting(id)) return
        entries.remove(id)
        if (entry.ticket.isNotEmpty()) driver.stop(entry.ticket)
    }
    fun cancelWaiting(id: String): Boolean {
        if (entries[id]?.prompt == null) return false
        entries.remove(id)
        return true
    }
    fun clear(driver: Driver) {
        if (reading) driver.stop(entries.values.first().ticket)
        entries.clear()
    }

    fun tick(now: Long, driver: Driver) {
        val head = entries.values.firstOrNull() ?: return
        val id = head.id
        fun finish(label: String) {
            entries.remove(id)
            driver.status(id, label)
        }
        if (head.since < 0) head.since = now
        val elapsed = now - head.since
        head.prompt?.let { prompt ->
            if (!driver.online()) {
                head.since = -1L
                driver.status(id, "Chờ Muse kết nối")
                return
            }
            if (!driver.available()) {
                if (elapsed >= 180_000) finish("Hết thời gian chờ gửi")
                else driver.status(id, "Chờ điện thoại rảnh")
                return
            }
            head.prompt = null // No transport retry, even if the acknowledgement gets lost.
            head.since = -1L
            driver.send(id, prompt)
            return
        }
        if (driver.waiting(id)) { head.since = -1L; return }
        if (driver.skipped(id)) return finish("Đã bỏ qua lượt đọc")
        val original = driver.text(id)
        val text = if (head.full) original else driver.brief(id, original)
        if (text.isBlank()) {
            if (elapsed >= 12_000) finish("Chưa có câu trả lời")
            else driver.status(id, "Chờ kết quả")
            return
        }
        val muted = driver.quietReason()
        val busy = driver.busyReason()
        if (head.ticket.isNotEmpty()) {
            val state = driver.progress(head.ticket)
            if (state == "completed") return finish(if (original == text) "Đã đọc" else "Đã đọc tóm tắt")
            if (state == "speaking" || state == "queued") {
                if (muted.isEmpty() && busy.isEmpty() && elapsed < 180_000) {
                    driver.status(id, if (state == "speaking") "Đang đọc" else "Chuẩn bị đọc")
                    return
                }
                driver.stop(head.ticket)
            }
            head.ticket = ""
            if (muted.isNotEmpty()) return finish(muted)
            if (elapsed >= 180_000 || head.attempts >= 2) return finish("Đọc bị gián đoạn")
            head.retryAt = now + 1_000
            head.since = now
            driver.status(id, busy.ifBlank { "Đang thử đọc lại" })
            return
        }
        if (muted.isNotEmpty()) return finish(muted)
        if (busy.isNotEmpty()) {
            if (elapsed >= 120_000) finish("Chưa đọc · $busy")
            else driver.status(id, busy)
            return
        }
        if (now < head.retryAt) return
        head.attempts++
        head.ticket = driver.speak(text)
        if (head.ticket.isEmpty()) {
            if (head.attempts >= 2) finish("Không phát được giọng đọc")
            else { head.retryAt = now + 1_500; driver.status(id, "Đang thử đọc lại") }
        } else {
            head.since = now
            driver.status(id, "Chuẩn bị đọc")
        }
    }
}
