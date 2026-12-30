package ai.muse.gadgeteverywhere

import java.text.Normalizer
import java.util.Locale

/** A transcript can only suggest a button. Only a tap may submit it. */
internal enum class ApprovalChoice(val label: String) {
    ALLOW("Duyệt một lần"), DENY("Từ chối");

    companion object {
        private fun parse(raw: String): ApprovalChoice? {
            val phrase = Normalizer.normalize(raw, Normalizer.Form.NFC).lowercase(Locale.ROOT)
                .trim().trimEnd('.', '!').trim().replace(Regex("\\s+"), " ")
            return when (phrase) {
                "duyệt một lần", "cho phép một lần", "đồng ý", "duyệt" -> ALLOW
                "từ chối", "không đồng ý", "không duyệt", "không cho phép" -> DENY
                else -> null
            }
        }

        fun suggest(matches: List<String>): ApprovalChoice? {
            val first = parse(matches.firstOrNull() ?: return null) ?: return null
            // Android also returns phonetic guesses. Never promote a lower-ranked result.
            val caution = Regex("""\b(không|đừng|chưa|khoan|đợi|chờ|nhưng|hoãn|hủy|huỷ|từ chối)\b""")
            for (other in matches.drop(1)) {
                val alternative = parse(other)
                if (alternative != null && alternative != first) return null
                if (alternative == null && caution.containsMatchIn(other.lowercase(Locale.ROOT))) return null
            }
            return first
        }
    }
}
