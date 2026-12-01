package io.github.gcbond.openhc.settings

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticLogTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun disablingConnectionDiagnosticsBypassesTheAndroidLogAndFileWriter() {
        val wasEnabled = DiagnosticLog.recordingEnabled
        try {
            DiagnosticLog.setRecordingEnabled(false)
            // In this JVM test android.util.Log.i is unavailable: the disabled path must return before calling it.
            DiagnosticLog.log("test", "should not be recorded")
            assertFalse(DiagnosticLog.recordingEnabled)
        } finally {
            DiagnosticLog.setRecordingEnabled(wasEnabled)
        }
    }

    @Test
    fun clearRemovesOnlyTheConnectionLogAndNewEntriesCanBeWritten() {
        val log = temp.newFile("openhc-diagnostic.log").apply { writeText("old attempt\n") }
        val crash = temp.newFile("openhc-last-crash.log").apply { writeText("keep crash\n") }
        val trust = temp.newFile("trust-store.bin").apply { writeText("synthetic trust data") }

        assertEquals(
            LogClearResult.CONNECTION_ONLY,
            clearDiagnosticLogs(false, { clearDiagnosticFile(log) }, { error("must not touch crash log") }),
        )
        assertFalse(log.exists())
        assertTrue(clearDiagnosticFile(log), "clearing an empty log is safe")
        assertEquals("keep crash\n", crash.readText())
        assertEquals("synthetic trust data", trust.readText())

        log.appendText("new attempt\n")
        assertEquals("new attempt\n", log.readText())
    }

    @Test
    fun clearDoesNotDeleteAPathThatIsNotARegularFile() {
        val path = temp.newFolder("openhc-diagnostic.log")
        assertFalse(clearDiagnosticFile(path))
        assertTrue(path.isDirectory)
    }

    @Test
    fun clearReportsFailureWhenTheLogCannotBeDeleted() {
        val existing = temp.newFile("openhc-diagnostic.log").apply { writeText("keep old attempt") }
        val resistant = object : File(existing.path) {
            override fun delete(): Boolean = false
        }
        assertFalse(clearDiagnosticFile(resistant))
        assertEquals("keep old attempt", existing.readText())
    }

    @Test
    fun clearingAllRemovesBothPrivateLogsButNotExportsOrTrust() {
        val log = temp.newFile("openhc-diagnostic.log")
        val crash = temp.newFile("openhc-last-crash.log")
        val export = temp.newFile("openhc-diagnostic-export.log").apply { writeText("keep export") }
        val trust = temp.newFile("trust-store.bin").apply { writeText("keep trust") }

        val result = clearDiagnosticLogs(true, { clearDiagnosticFile(log) }, { clearDiagnosticFile(crash) })
        assertEquals(LogClearResult.BOTH, result)
        assertFalse(log.exists())
        assertFalse(crash.exists())
        assertEquals("keep export", export.readText())
        assertEquals("keep trust", trust.readText())
        crash.writeText("new crash")
        assertEquals("new crash", crash.readText())
    }

    @Test
    fun clearingAllAttemptsBothAndReportsPartialFailure() {
        val log = temp.newFolder("openhc-diagnostic.log")
        val crash = temp.newFile("openhc-last-crash.log")
        val result = clearDiagnosticLogs(true, { clearDiagnosticFile(log) }, { clearDiagnosticFile(crash) })
        assertEquals(LogClearResult.CONNECTION_FAILED, result)
        assertTrue(log.isDirectory)
        assertFalse(crash.exists())
        assertEquals(LogClearResult.CRASH_FAILED, clearDiagnosticLogs(true, { true }, { false }))
        assertEquals(LogClearResult.NONE, clearDiagnosticLogs(true, { false }, { false }))
    }
}
