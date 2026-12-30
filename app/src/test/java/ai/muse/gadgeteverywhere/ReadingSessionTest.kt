package ai.muse.gadgeteverywhere

import org.junit.Assert.*
import org.junit.Test

class ReadingSessionTest {
    @Test fun handoffCanBeCancelledAndIsExclusiveToCallMode() {
        val r = ReadingSession()
        r.begin("a", "call", "hello")
        assertFalse(r.transition("a", "handoff"))
        r.transition("a", "playing")
        assertTrue(r.transition("a", "handoff"))
        assertTrue(r.current.active)
        assertEquals("busy", r.begin("b", "read", "hello"))
        assertTrue(r.transition("a", "stopped"))
        assertFalse(r.transition("a", "completed"))
        r.begin("b", "read", "hello")
        r.transition("b", "playing")
        assertFalse(r.transition("b", "handoff"))
    }

    @Test fun interruptedOrFailedPlaybackMustNotStartACall() {
        val r = ReadingSession()
        r.begin("a", "call", "title")
        r.transition("a", "playing")
        assertFalse(r.transition("a", "completed"))
        r.transition("a", "handoff")
        assertTrue(r.transition("a", "completed"))
        assertFalse(r.current.active)
    }

    @Test fun sameIdWithDifferentContentDoesNotMasqueradeAsASuccess() {
        val r = ReadingSession()
        r.begin("a", "read", "first")
        assertEquals("conflict", r.begin("a", "read", "second"))
        assertEquals("conflict", r.begin("a", "call", "first"))
    }

    @Test fun deliveryIsIdempotentEvenAfterCompletion() {
        val r = ReadingSession()
        assertEquals("accepted", r.begin("one", "read", "title"))
        assertEquals("duplicate", r.begin("one", "read", "title"))
        assertEquals("busy", r.begin("two", "full", "other"))
        assertTrue(r.transition("one", "playing"))
        assertTrue(r.transition("one", "completed"))
        assertEquals("duplicate", r.begin("one", "read", "title"))
        assertEquals("accepted", r.begin("two", "full", "other"))
        assertFalse(r.transition("one", "error"))
        assertEquals("two", r.current.id)
        assertEquals("preparing", r.current.state)
    }

    @Test fun stoppedFetchCannotResumeOrOpenTheMicrophone() {
        val r = ReadingSession()
        r.begin("a", "call", "hello")
        assertTrue(r.transition("a", "stopped"))
        assertFalse(r.transition("a", "playing"))
        assertFalse(r.transition("a", "completed"))
        assertEquals("stopped", r.current.state)
    }

    @Test fun pauseAndReplayOnlyOnTheCurrentClip() {
        val r = ReadingSession()
        r.begin("a", "read", "hello")
        assertFalse(r.transition("a", "paused"))
        assertTrue(r.transition("a", "playing"))
        assertTrue(r.transition("a", "paused"))
        assertFalse(r.transition("other", "playing"))
        assertTrue(r.transition("a", "playing"))
        assertTrue(r.transition("a", "error", "mạng"))
        assertEquals("mạng", r.current.error)
        assertFalse(r.transition("a", "completed"))
        assertFalse(r.current.active)
    }
}
