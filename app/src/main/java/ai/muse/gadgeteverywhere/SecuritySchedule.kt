package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Smart daily security-check scheduler for Pixel 4 Desk Robot:
 * - Strictly caps automatic camera checks at [MAX_DAILY_CHECKS] (3) per calendar day,
 *   persisted in [AppSettings] so restarts never reset or exceed the daily quota.
 * - Distributes the 3 checks across 3 natural workday windows (Morning / Afternoon / Evening)
 *   with a minimum 3-hour gap between checks, and stays completely off during night hours.
 */
object SecuritySchedule {
    const val MAX_DAILY_CHECKS = 3
    const val MIN_CHECK_GAP_MS = 3L * 3600_000L
    const val OWNER_ACTIVE_SKIP_MS = 15L * 60_000L

    private const val KEY_DATE = "security_check_date"
    private const val KEY_COUNT = "security_check_count"
    private const val KEY_SLOTS = "security_check_slots"
    private const val KEY_LAST_MS = "security_last_check_ms"
    private const val KEY_LAST_OUTCOME = "security_last_outcome"

    data class Slot(val id: String, val labelVi: String, val startMin: Int, val endMin: Int)

    val SLOTS = listOf(
        Slot("morning", "Sáng (07:30–12:00)", 7 * 60 + 30, 12 * 60),
        Slot("afternoon", "Chiều (12:00–17:30)", 12 * 60, 17 * 60 + 30),
        Slot("evening", "Tối (17:30–22:30)", 17 * 60 + 30, 22 * 60 + 30),
    )

    data class DailyState(
        val dateKey: String,
        val count: Int,
        val slotsDone: Set<String>,
        val lastCheckMs: Long,
        val lastOutcome: String,
    )

    private val lock = Any()

    internal fun dateKeyFor(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epochMs))

    internal fun minuteOfDayFor(epochMs: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMs }
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    /** Pure decision logic for unit testing without Android storage dependencies. */
    internal fun chooseDueSlot(
        state: DailyState,
        todayKey: String,
        minuteOfDay: Int,
        nowEpochMs: Long,
        sinceUserActivityMs: Long,
    ): Slot? {
        val used = if (state.dateKey == todayKey) state.count else 0
        if (used >= MAX_DAILY_CHECKS) return null
        val doneSlots = if (state.dateKey == todayKey) state.slotsDone else emptySet()
        val slot = SLOTS.firstOrNull { minuteOfDay in it.startMin until it.endMin } ?: return null
        if (slot.id in doneSlots) return null
        if (state.lastCheckMs > 0L && nowEpochMs - state.lastCheckMs < MIN_CHECK_GAP_MS) return null
        // Don't burn a daily check right while the user is actively touching the device or calling.
        if (sinceUserActivityMs in 0L until OWNER_ACTIVE_SKIP_MS) return null
        return slot
    }

    internal fun nextWindowLabel(state: DailyState, todayKey: String, minuteOfDay: Int): String {
        val used = if (state.dateKey == todayKey) state.count else 0
        if (used >= MAX_DAILY_CHECKS) return "Đã đủ $MAX_DAILY_CHECKS/$MAX_DAILY_CHECKS lượt hôm nay"
        val doneSlots = if (state.dateKey == todayKey) state.slotsDone else emptySet()
        val next = SLOTS.firstOrNull { it.id !in doneSlots && minuteOfDay < it.endMin }
        return next?.labelVi ?: "Ngày mai · ${SLOTS.first().labelVi}"
    }

    fun readState(context: Context, nowEpochMs: Long = System.currentTimeMillis()): DailyState = synchronized(lock) {
        val today = dateKeyFor(nowEpochMs)
        val s = try { AppSettings.read(context) } catch (_: Exception) { return DailyState(today, 0, emptySet(), 0L, "") }
        val savedDate = s.optString(KEY_DATE, "")
        val lastMs = s.optLong(KEY_LAST_MS, 0L)
        val lastOutcome = s.optString(KEY_LAST_OUTCOME, "")
        if (savedDate != today) {
            return DailyState(today, 0, emptySet(), lastMs, lastOutcome)
        }
        val count = s.optInt(KEY_COUNT, 0).coerceIn(0, MAX_DAILY_CHECKS)
        val slots = mutableSetOf<String>()
        val arr = s.optJSONArray(KEY_SLOTS)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if (id.isNotEmpty()) slots.add(id)
            }
        }
        DailyState(today, count, slots, lastMs, lastOutcome)
    }

    fun dueSlotNow(
        context: Context,
        sinceUserActivityMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Slot? {
        val state = readState(context, nowEpochMs)
        return chooseDueSlot(
            state = state,
            todayKey = dateKeyFor(nowEpochMs),
            minuteOfDay = minuteOfDayFor(nowEpochMs),
            nowEpochMs = nowEpochMs,
            sinceUserActivityMs = sinceUserActivityMs,
        )
    }

    /** Atomically records a completed check slot so restarts can never exceed 3 checks/day. */
    fun recordCheck(
        context: Context,
        slotId: String,
        outcome: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): DailyState = synchronized(lock) {
        val today = dateKeyFor(nowEpochMs)
        val cur = readState(context, nowEpochMs)
        val nextSlots = (cur.slotsDone + slotId).toMutableSet()
        val nextCount = (cur.count + 1).coerceAtMost(MAX_DAILY_CHECKS)
        try {
            val s = AppSettings.read(context)
                .put(KEY_DATE, today)
                .put(KEY_COUNT, nextCount)
                .put(KEY_SLOTS, JSONArray(nextSlots.toList()))
                .put(KEY_LAST_MS, nowEpochMs)
                .put(KEY_LAST_OUTCOME, outcome.take(80))
            AppSettings.write(context, s)
        } catch (_: Exception) {
        }
        DailyState(today, nextCount, nextSlots, nowEpochMs, outcome.take(80))
    }

    fun summaryText(context: Context, nowEpochMs: Long = System.currentTimeMillis()): String {
        val today = dateKeyFor(nowEpochMs)
        val state = readState(context, nowEpochMs)
        val next = nextWindowLabel(state, today, minuteOfDayFor(nowEpochMs))
        return "Kiểm tra an ninh: ${state.count}/$MAX_DAILY_CHECKS lần hôm nay · Tiếp: $next"
    }
}
