package ai.muse.gadgeteverywhere

/** One foreground reading. A late reply, player callback or old popup cannot operate on its successor. */
internal class ReadingSession {
    data class Item(val id: String, val mode: String, val title: String, val state: String,
                    val error: String = "", val fingerprint: List<Byte> = emptyList()) {
        val active get() = state == "preparing" || state == "playing" || state == "paused" || state == "handoff"
    }

    private val recent = LinkedHashMap<String, Item>()
    @Volatile var current = Item("", "", "", "idle")
        private set

    @Synchronized fun find(id: String) = recent[id]

    @Synchronized fun begin(id: String, mode: String, title: String, fingerprint: List<Byte> = emptyList()): String {
        recent[id]?.let { return if (it.mode == mode && it.title == title && it.fingerprint == fingerprint) "duplicate" else "conflict" }
        if (current.active) return "busy"
        current = Item(id, mode, title, "preparing", fingerprint = fingerprint)
        recent[id] = current
        while (recent.size > 40) recent.remove(recent.keys.first())
        return "accepted"
    }

    @Synchronized fun transition(id: String, state: String, error: String = ""): Boolean {
        val old = current
        if (id != old.id || !old.active) return false
        val allowed = when (state) {
            "stopped", "error" -> true
            "playing" -> old.state == "preparing" || old.state == "paused"
            "paused" -> old.state == "playing"
            "handoff" -> old.mode == "call" && old.state == "playing"
            "completed" -> if (old.mode == "call") old.state == "handoff" else old.state == "playing"
            "sent" -> old.state == "preparing" && old.mode == "chat"
            else -> false
        }
        if (!allowed) return false
        current = old.copy(state = state, error = error)
        recent[id] = current
        return true
    }
}
