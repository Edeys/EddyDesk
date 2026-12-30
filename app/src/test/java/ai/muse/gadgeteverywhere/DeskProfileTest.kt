package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeskProfileTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun emptyOrMalformedFieldsFallBackToNeutralDefaults() {
        assertEquals(DeskProfile(), DeskProfile.fromFields("\t", "\r\n", "?", "", true))
    }

    @Test fun profileUsesCleanSingleLineNamesAndBoundedTimerValues() {
        val profile = DeskProfile.fromFields(" Mây\n", " Mai ", "200", "0", false)
        assertEquals(DeskProfile("Mây", "Mai", 180, 1, false), profile)
        assertEquals("a".repeat(31), DeskProfile.fromFields("a".repeat(31) + "🙂", "", "", "", true).robot)
    }

    @Test fun invalidFaceModelLeavesNoStagedFileAndDoesNotReplaceAnExistingModel() {
        val target = FaceModel.file(temp.root)
        assertFalse(target.exists())
        assertThrows(IllegalArgumentException::class.java) {
            FaceModel.install(temp.root, "invalid".byteInputStream())
        }
        assertFalse(target.exists())
        target.writeText("existing")
        assertThrows(IllegalArgumentException::class.java) {
            FaceModel.install(temp.root, ByteArray(0).inputStream())
        }
        assertEquals("existing", target.readText())
        assertEquals(listOf(target), target.parentFile!!.listFiles()!!.toList())
    }
}
