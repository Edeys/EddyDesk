package ai.muse.gadgeteverywhere

/** Extract a short lead from the answer already received. Never send a second prompt. */
internal object LinkReading {
    private val breaks = Regex("""(?<=[.!?…])\s+|\n+""")
    private val heading = Regex("""(?i)^(tóm tắt|ý chính|tóm lược)\s*:?\s*""")
    private val wakeName = Regex("""(?i)(eddy|ed[ .-]*dy|muse|e[ .-]*đi|ê[ .-]*đi)""")

    fun canListen(text: String) = !wakeName.containsMatchIn(text)

    fun brief(text: String): String {
        if (text.length <= 550) return text
        val lead = text.trim().replaceFirst(heading, "").ifBlank { text }
        val paragraph = lead.substringBefore("\n\n")
        val source = if (paragraph.length >= 75) paragraph else lead
        val summary = StringBuilder()
        for (sentence in source.split(breaks, limit = 4).take(3)) {
            if (summary.length + sentence.length > 430) break
            if (summary.isNotEmpty()) summary.append(' ')
            summary.append(sentence.trim())
            if (summary.length >= 260) break
        }
        val excerpt = if (summary.length >= 65) summary.toString() else
            source.take(330).substringBeforeLast(' ').trimEnd { it.isHighSurrogate() } + "…"
        return excerpt.trimEnd() + " Muốn nghe tiếp, anh nói “đọc đầy đủ bài này”."
    }
}
