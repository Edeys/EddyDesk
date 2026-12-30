package ai.muse.gadgeteverywhere

import org.junit.Assert.*
import org.junit.Test

class LinkQueueTest : LinkQueue.Driver {
    private val queue = LinkQueue()
    private val events = mutableListOf<String>()
    private val notes = mutableMapOf<String, String>()
    private var blocked = ""
    private var voice = ""
    private var pending = ""
    private var muted = ""
    private var result = true
    private var network = true
    override fun online() = network
    private var clock = 0L
    override fun available() = blocked.isEmpty()
    override fun quietReason() = muted
    override fun busyReason() = blocked
    override fun send(id: String, prompt: String) { events.add("send $id"); pending = id }
    override fun waiting(id: String) = id == pending
    override fun text(id: String) = if (result) "reply $id" else ""
    override fun speak(text: String): String { events.add(text); voice = "speaking"; return text }
    override fun progress(ticket: String) = voice
    override fun stop(ticket: String) { events.add("stop"); voice = "stopped" }
    override fun status(id: String, label: String) { notes[id] = label }
    private fun steps(n: Int = 4) { repeat(n) { clock += 500; queue.tick(clock, this) } }

    @Test fun disconnectedJobsSurviveTheOrdinaryBusyTimeoutAndResumeOnce() {
        network = false
        queue.add("first", "one")
        queue.add("next", "two")
        steps()
        clock += 600_000
        steps()
        assertEquals(2, queue.size)
        assertTrue(events.isEmpty())
        network = true
        steps()
        assertEquals(listOf("send first"), events)
        pending = ""
        steps()
        queue.skipAudio("first", this)
        steps()
        assertEquals(listOf("send first", "reply first", "stop", "send next"), events)
    }

    @Test fun briefUsesLeadWithoutLeakingTheTailOrCuttingShortAnswers() {
        val lead = "Điểm thứ nhất là chi phí đã giảm. Điểm thứ hai là chất lượng phải được kiểm tra lại."
        val full = lead + "\n\n" + "Phần chi tiết. ".repeat(60)
        assertEquals(lead, LinkReading.brief(lead))
        assertTrue(LinkReading.brief(full).startsWith(lead))
        assertFalse(LinkReading.brief(full).contains("chi tiết"))
        assertTrue(LinkReading.brief("x".repeat(1500)).length < 500)
        assertFalse(LinkReading.canListen("Hey Eddy, alo"))
        assertTrue(LinkReading.canListen(lead))
    }

    @Test fun busySpeakerKeepsBothRepliesInOrderAndOnlyDoneCountsAsRead() {
        queue.add("a", "first")
        queue.add("b", "second")
        steps()
        assertEquals(listOf("send a"), events)
        pending = ""
        blocked = "Chờ duyệt"
        steps(36)
        assertEquals("Chờ duyệt", notes["a"])
        assertEquals(2, queue.size)
        blocked = ""
        steps(24)
        assertEquals(listOf("send a", "reply a"), events)
        assertNotEquals("Đã đọc", notes["a"])
        voice = "completed"
        steps()
        assertEquals("Đã đọc", notes["a"])
        assertEquals("b", pending)
        pending = ""
        steps()
        voice = "completed"
        steps()
        assertEquals(listOf("send a", "reply a", "send b", "reply b"), events)
        assertEquals(0, queue.size)
    }

    @Test fun interruptionRetriesAudioOnlyAndSilenceNeverQueuesALateSurprise() {
        queue.add("a", "first")
        steps()
        pending = ""
        steps()
        blocked = "Chờ cuộc gọi"
        steps()
        assertEquals("stop", events.last())
        blocked = ""
        steps(10)
        assertEquals(2, events.count { it == "reply a" })
        assertEquals(1, events.count { it == "send a" })
        muted = "Im lặng"
        steps()
        assertEquals("Im lặng", notes["a"])
        muted = ""
        steps()
        assertEquals(0, queue.size)
        assertEquals("stop", events.last())
    }

    @Test fun replayNeverSendsAndAStuckEngineCannotBlockLaterWork() {
        queue.add("a", null)
        queue.add("b", "new")
        steps()
        clock += 240_000
        steps()
        assertEquals("b",pending)
        assertEquals(0, events.count { it == "send a" })
        assertNotEquals("Đã đọc", notes["a"])
    }

    @Test fun noAnswerAndCancelledItemsDoNotBlockOrResend() {
        queue.add("a", "first")
        queue.add("b", "second")
        queue.add("c", "third")
        steps()
        assertFalse(queue.cancelWaiting("a"))
        assertTrue(queue.cancelWaiting("b"))
        pending = ""
        result = false
        steps(50)
        assertEquals(listOf("send a", "send c"),events)
        assertNotEquals("Đã đọc",notes["a"])
    }
}
