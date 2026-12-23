package com.aliothmoon.maafw.remote.recovery

import com.aliothmoon.maafw.remote.internal.PowerController
import com.aliothmoon.maafw.remote.internal.ScreenManager
import com.aliothmoon.maafw.remote.internal.XmsfFirewall
import com.aliothmoon.maafw.third.Ln

interface RecoveryActions {
    fun clearForcedDisplaySize(): Boolean
    fun restorePanelIfAwake(): Boolean
    fun restoreXmsf(): Boolean
}

object SystemRecoveryActions : RecoveryActions {
    override fun clearForcedDisplaySize(): Boolean = ScreenManager.clearForcedDisplaySize()
    override fun restorePanelIfAwake(): Boolean = PowerController.restorePanelIfAwake()
    override fun restoreXmsf(): Boolean = XmsfFirewall.restoreIfNeeded()
}

object RecoveryExecutor {
    private const val TAG = "RecoveryExecutor"

    fun recover(
        journal: RecoveryJournal,
        currentBootId: String,
        actions: RecoveryActions = SystemRecoveryActions,
    ): RecoveryJournal {
        if (journal.isEmpty) return RecoveryJournal()

        val sameBoot = journal.bootId.isNotEmpty() && journal.bootId == currentBootId
        Ln.i(
            "$TAG: recovering ownerPid=${journal.ownerPid} sameBoot=$sameBoot " +
                "display=${journal.displaySizeForced} panel=${journal.panelOff} " +
                "xmsf=${journal.xmsfCut}"
        )

        var remainDisplay = false
        if (journal.displaySizeForced) {
            val ok = runStep("display_size") { actions.clearForcedDisplaySize() }
            if (!ok) remainDisplay = true
        }

        var remainPanel = false
        if (journal.panelOff) {
            if (sameBoot) {
                val ok = runStep("panel") { actions.restorePanelIfAwake() }
                if (!ok) remainPanel = true
            } else {
                Ln.i("$TAG: skip panel restore across reboot")
            }
        }

        var remainXmsf = false
        if (journal.xmsfCut) {
            if (sameBoot) {
                val ok = runStep("xmsf") { actions.restoreXmsf() }
                if (!ok) remainXmsf = true
            } else {
                Ln.i("$TAG: skip xmsf restore across reboot")
            }
        }

        return RecoveryJournal(
            ownerPid = 0,
            bootId = currentBootId,
            displaySizeForced = remainDisplay,
            panelOff = remainPanel,
            xmsfCut = remainXmsf,
        )
    }

    private inline fun runStep(name: String, block: () -> Boolean): Boolean =
        runCatching(block).onFailure {
            Ln.e("$TAG: step $name threw: ${it.message}")
        }.getOrDefault(false)
}
