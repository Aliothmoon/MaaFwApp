package com.aliothmoon.maafw.remote.recovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryExecutorTest {

    private class FakeActions(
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
    }

    @Test
    fun `same boot recovers all three dirty flags and returns empty journal`() {
        val actions = FakeActions()
        val journal = RecoveryJournal(
            ownerPid = 100,
            bootId = "boot-1",
            displaySizeForced = true,
            panelOff = true,
            xmsfCut = true,
        )

        val remaining = RecoveryExecutor.recover(journal, "boot-1", actions)

        assertTrue(remaining.isEmpty)
        assertEquals(listOf("display", "panel", "xmsf"), actions.calls)
    }

    @Test
    fun `across reboot recovers displaySizeForced but skips panel and xmsf`() {
        val actions = FakeActions()
        val journal = RecoveryJournal(
            ownerPid = 100,
            bootId = "boot-old",
            displaySizeForced = true,
            panelOff = true,
            xmsfCut = true,
        )

        val remaining = RecoveryExecutor.recover(journal, "boot-new", actions)

        assertTrue(remaining.isEmpty)
        assertEquals(listOf("display"), actions.calls)
    }

    @Test
    fun `partial failures stay recorded in remaining journal while successful steps clear`() {
        val actions = FakeActions(displayOk = true, panelOk = false, xmsfOk = true)
        val journal = RecoveryJournal(
            ownerPid = 100,
            bootId = "boot-1",
            displaySizeForced = true,
            panelOff = true,
            xmsfCut = true,
        )

        val remaining = RecoveryExecutor.recover(journal, "boot-1", actions)

        assertFalse(remaining.isEmpty)
        assertFalse(remaining.displaySizeForced)
        assertTrue(remaining.panelOff)
        assertFalse(remaining.xmsfCut)
        assertEquals(0, remaining.ownerPid)
    }
}
