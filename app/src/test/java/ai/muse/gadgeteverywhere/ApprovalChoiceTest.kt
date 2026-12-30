package ai.muse.gadgeteverywhere

import org.junit.Assert.*
import org.junit.Test

class ApprovalChoiceTest {
    @Test fun exactDecisionsOnly() {
        for (phrase in listOf("Duyệt một lần.", "CHO PHÉP một lần!", "Đồng ý", "duyệt")) {
            assertEquals(ApprovalChoice.ALLOW, ApprovalChoice.suggest(listOf(phrase)))
        }
        for (phrase in listOf("Từ chối", "Không đồng ý.", "không duyệt", "KHÔNG cho phép")) {
            assertEquals(ApprovalChoice.DENY, ApprovalChoice.suggest(listOf(phrase)))
        }
    }

    @Test fun ambiguityNeverDefaultsToYes() {
        for (phrase in listOf("", "Ừ", "không", "Đồng ý?", "đồng ý nhưng đợi đã", "chưa duyệt",
            "chưa đồng ý", "đừng từ chối", "không cần anh duyệt", "duyệt tất cả", "dong y", "luôn cho phép")) {
            assertNull(phrase, ApprovalChoice.suggest(listOf(phrase)))
        }
        assertNull(ApprovalChoice.suggest(emptyList()))
        assertEquals(ApprovalChoice.ALLOW, ApprovalChoice.suggest(listOf("duyệt một lần", "sệt một lần")))
        assertNull(ApprovalChoice.suggest(listOf("sệt một lần", "duyệt một lần")))
        assertNull(ApprovalChoice.suggest(listOf("Đồng ý", "Không đồng ý")))
        assertNull(ApprovalChoice.suggest(listOf("Đồng ý", "Đợi đã")))
        assertEquals(ApprovalChoice.DENY, ApprovalChoice.suggest(listOf("Từ chối", "Không duyệt")))
    }
}
