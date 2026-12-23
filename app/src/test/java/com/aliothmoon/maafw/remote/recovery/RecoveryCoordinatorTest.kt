package com.aliothmoon.maafw.remote.recovery

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecoveryCoordinatorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val immediateLease = RecoveryLeaseAcquirer { _, _, _ -> RecoveryLease {} }
    private val busyLease = RecoveryLeaseAcquirer { _, _, _ -> null }

    private class RecordingActions(
        var displayOk: Boolean = true,
        var panelOk: Boolean = true,
        var xmsfOk: Boolean = true,
    ) : RecoveryActions {
        val calls = mutableListOf<String>()

        override fun clearForcedDisplaySize(): Boolean {
            calls += "display"
            return displayOk
        }

        override fun restorePanelIfAwake(): Boolean {
            calls += "panel"
            return panelOk
        }

        override fun restoreXmsf(): Boolean {
            calls += "xmsf"
            return xmsfOk
        }

        override fun restoreTouchDisableMode(value: String): Boolean {
            calls += "touch_disable_mode:$value"
            return true
        }
    }

    @Before
    fun setUp() = RecoveryCoordinator.resetForTest()

    @After
    fun tearDown() = RecoveryCoordinator.resetForTest()

    @Test
    fun `crash recovery skips when ownerPid belongs to a newer service`() {
        val file = File(temp.root, "journal.json")
        RecoveryJournalFile.writeAtomic(
            file,
            RecoveryJournal(ownerPid = 200, bootId = "b1", displaySizeForced = true),
        )
        val actions = RecordingActions()

        val outcome = RecoveryCoordinator.runCrashRecovery(
            journalFile = file,
            socketName = "sock",
            deadPid = 100,
            currentBootId = "b1",
            leaseAcquirer = immediateLease,
            actions = actions,
        )

        assertEquals(CrashRecoveryOutcome.STALE_OWNER, outcome)
        assertTrue(actions.calls.isEmpty())
        assertTrue(file.isFile)
    }

    @Test
    fun `crash recovery recovers matching deadPid and removes journal`() {
        val file = File(temp.root, "journal.json")
        RecoveryJournalFile.writeAtomic(
            file,
            RecoveryJournal(ownerPid = 100, bootId = "b1", displaySizeForced = true, xmsfCut = true),
        )
        val actions = RecordingActions()

        val outcome = RecoveryCoordinator.runCrashRecovery(
            journalFile = file,
            socketName = "sock",
            deadPid = 100,
            currentBootId = "b1",
            leaseAcquirer = immediateLease,
            actions = actions,
        )

        assertEquals(CrashRecoveryOutcome.RECOVERED, outcome)
        assertEquals(listOf("display", "xmsf"), actions.calls)
        assertFalse(file.exists())
    }

    @Test
    fun `crash recovery reports LEASE_BUSY when lease is contended`() {
        val file = File(temp.root, "journal.json")
        RecoveryJournalFile.writeAtomic(
            file,
            RecoveryJournal(ownerPid = 100, bootId = "b1", displaySizeForced = true),
        )

        val outcome = RecoveryCoordinator.runCrashRecovery(
            journalFile = file,
            socketName = "sock",
            deadPid = 100,
            currentBootId = "b1",
            leaseAcquirer = busyLease,
            actions = RecordingActions(),
        )

        assertEquals(CrashRecoveryOutcome.LEASE_BUSY, outcome)
        assertTrue(file.isFile)
    }

    @Test
    fun `ensureSessionReady adopts previous owner dirty journal and runs legacy check`() {
        val file = File(temp.root, "journal.json")
        RecoveryJournalFile.writeAtomic(
            file,
            RecoveryJournal(ownerPid = 100, bootId = "b1", displaySizeForced = true, panelOff = true),
        )
        val actions = RecordingActions(displayOk = true, panelOk = false)
        var legacyChecked = false

        val ok = RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "b1",
            journalFile = file,
            socketName = "sock",
            leaseAcquirer = immediateLease,
            actions = actions,
            legacyScreenRecover = { legacyChecked = true },
        )

        assertTrue(ok)
        assertTrue(legacyChecked)
        assertEquals(listOf("display", "panel"), actions.calls)
        val adopted = RecoveryJournalFile.read(file)!!
        assertEquals(200, adopted.ownerPid)
        assertFalse(adopted.displaySizeForced)
        assertTrue(adopted.panelOff)
    }

    @Test
    fun `runEmergencyCleanupUnderLease skips duplicate cleanup if newer pid took over`() {
        val file = File(temp.root, "journal.json")
        RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 100,
            currentBootId = "b1",
            journalFile = file,
            socketName = "sock",
            leaseAcquirer = immediateLease,
            actions = RecordingActions(),
            legacyScreenRecover = {},
        )
        RecoveryJournalStore.setDisplaySizeForced(true)
        // 模拟新实例已接管磁盘日志
        RecoveryJournalFile.writeAtomic(
            file,
            RecoveryJournal(ownerPid = 200, bootId = "b1", displaySizeForced = true),
        )

        var cleaned = false
        RecoveryCoordinator.runEmergencyCleanupUnderLease { cleaned = true }

        assertFalse(cleaned)
        assertFalse(RecoveryJournalStore.isActive())
    }
}
