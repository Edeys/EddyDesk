package ai.muse.gadgeteverywhere

import org.junit.Assert.*
import org.junit.Test

class DeskPolicyTest {
    private fun row(id: String, source: String, status: String = "todo", time: Long = 1L) =
        DeskBoardStore.TaskItem(id, "Tên", "", status, source, time)

    @Test fun oldChatAndExpiredBannersDoNotInflateWorkOrDisappear() {
        val rows = listOf(
            row("approval_latest", "approval", "pending_approval"),
            row("msg_1", "eddy"), row("s", "security"), row("v", "vip"),
            row("manual", "user"), row("old", "user", "done"), row("task", "eddy", "in_progress"),
            row("needs_review", "eddy", "pending_approval"),
        )
        assertEquals(listOf("manual", "task", "needs_review"), DeskPolicy.filter(rows, "open").map { it.id })
        assertEquals(listOf("approval_latest", "msg_1", "s", "v"), DeskPolicy.filter(rows, "notices").map { it.id })
        assertEquals(listOf("needs_review"), DeskPolicy.filter(rows, "pending_approval").map { it.id })
        assertEquals(rows, DeskPolicy.filter(rows, "all"))
    }

    @Test fun noticesHaveRoomEvenWithAFullListOfRealWork() {
        val rows = listOf(row("chat", "notice", time = 9), row("save", "pc"),
            row("urgent", "user", "pending_approval"), row("old", "notice"), row("next", "vip", time = 8))
        assertEquals(listOf("chat", "save", "urgent", "next"), DeskPolicy.retain(rows, 2)?.map { it.id })
    }

    @Test fun aFullBoardRejectsNewWorkInsteadOfEvictingASavedArticle() {
        val rows = listOf(row("new", "user", time = 9), row("saved", "pc"), row("review", "eddy", "pending_approval"))
        assertEquals(null, DeskPolicy.retain(rows, 2))
        val finished = rows[1].copy(status = "done")
        assertEquals(listOf("new", "review"), DeskPolicy.retain(listOf(rows[0], finished, rows[2]), 2)?.map { it.id })
    }

    @Test fun theMostRecentCompletedItemsSurviveWhenHistoryIsFull() {
        val rows = listOf(row("first", "pc", "done", 1), row("open", "user"), row("recent", "user", "done", 5))
        assertEquals(listOf("open", "recent"), DeskPolicy.retain(rows, 2)?.map { it.id })
    }

    @Test fun localReadingListDoesNotLeakIntoCloudTaskSummaries() {
        val rows = listOf(row("saved", "pc"), row("real", "user"), row("finished", "pc", "done"))
        assertEquals(listOf("saved"), DeskPolicy.filter(rows, "saved").map { it.id })
        assertEquals(listOf("real"), DeskPolicy.filter(rows, "open").map { it.id })
        assertEquals(listOf("real"), DeskPolicy.filter(rows, "todo").map { it.id })
        assertFalse(DeskPolicy.canShare(rows.first()))
        assertTrue(DeskPolicy.canShare(row("task", "eddy")))
        assertFalse(DeskPolicy.canShare(row("s", "security")))
    }

    @Test fun scopeChangesPaymentsAndAmbiguousActionsStayInMuse() {
        for (text in listOf("Chuyển tiền vào tài khoản", "Cho phép vĩnh viễn", "Always allow access",
            "Mua hàng từ cửa hàng", "Xác nhận thanh toán", "payment request", "Đọc tên \u202eabc")) {
            assertTrue(text, DeskPolicy.reviewInMuse(text))
        }
        assertFalse(DeskPolicy.reviewInMuse("Xem tệp báo cáo tháng 12"))
        assertFalse(DeskPolicy.isDecision("Allow", true))
        assertFalse(DeskPolicy.isDecision("Cho phép", true))
    }

    @Test fun onlyUnambiguousSingleUseActionsQualify() {
        listOf("Cho phép một lần", "Duyệt", "ALLOW ONCE", "Phê duyệt lần này").forEach {
            assertTrue(it, DeskPolicy.isDecision(it, true))
        }
        listOf("Cho phép luôn", "Xác nhận thanh toán", "Allow always", "Allow all", "Approve all", "Có", "OK", "Cho phép tất cả", "Allow access forever", "Từ chối").forEach {
            assertFalse(it, DeskPolicy.isDecision(it, true))
        }
        assertTrue(DeskPolicy.isDecision("Từ chối", false))
        assertFalse(DeskPolicy.isDecision("Từ chối tất cả", false))
    }

    @Test fun resolvedNotificationsDoNotAskAgain() {
        for (text in listOf("Không cần anh duyệt nữa", "Đã được phê duyệt", "Không còn chờ bạn xác nhận",
            "Already approved", "No approval is required", "Approval expired")) {
            assertTrue(text, DeskPolicy.noDecisionNeeded(text))
        }
        assertFalse(DeskPolicy.noDecisionNeeded("Cần anh xác nhận yêu cầu"))
    }

    @Test fun expiredOrUnseenCardCannotReceiveATap() {
        assertTrue(DeskPolicy.canDecide("a", "a", "a", "pending", 999, 1000))
        assertFalse(DeskPolicy.canDecide("a", "a", "a", "pending", 1000, 1000))
        assertFalse(DeskPolicy.canDecide("a", "b", "a", "pending", 999, 1000))
        assertFalse(DeskPolicy.canDecide("a", "a", "b", "pending", 999, 1000))
        assertFalse(DeskPolicy.canDecide("a", "a", "a", "cancelled", 999, 1000))
    }

    @Test fun tappingClockShouldNotStartACallAndWakeHintsReflectTheMic() {
        assertFalse(DeskPolicy.standbyLabel("connected", false).contains("HEY"))
        assertTrue(DeskPolicy.standbyLabel("connected", true).contains("HEY"))
        assertFalse(DeskPolicy.standbyLabel("connecting", true).contains("HEY"))
    }
}
