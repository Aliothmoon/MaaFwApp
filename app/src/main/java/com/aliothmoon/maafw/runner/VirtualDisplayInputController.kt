package com.aliothmoon.maafw.runner

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.view.KeyEvent
import com.aliothmoon.maafw.MaaDispatchers
import com.aliothmoon.maafw.constant.TextInjectResult
import com.aliothmoon.maafw.privileged.PrivilegedServicePort
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

enum class PreviewInputFailure {
    SEND_FAILED,
    PASTE_UNSUPPORTED,
}

sealed interface ClipSnapshot {
    data class Value(val clip: ClipData) : ClipSnapshot
    data object Empty : ClipSnapshot
    data object Unreadable : ClipSnapshot
}

interface ClipboardPort {
    fun snapshot(): ClipSnapshot
    fun setText(text: String): Boolean
    fun currentText(): String?
    fun restore(snapshot: ClipSnapshot)
}

interface RemoteInputPort {
    suspend fun injectText(text: String): Int
    suspend fun sendKey(keyCode: Int, metaState: Int): Boolean
}

class AndroidClipboardPort(context: Context) : ClipboardPort {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    override fun snapshot(): ClipSnapshot {
        val cm = clipboard ?: return ClipSnapshot.Unreadable
        val hasClip = runCatching { cm.hasPrimaryClip() }.getOrElse { return ClipSnapshot.Unreadable }
        if (!hasClip) return ClipSnapshot.Empty
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return ClipSnapshot.Unreadable
        return ClipSnapshot.Value(clip)
    }

    override fun setText(text: String): Boolean {
        val cm = clipboard ?: return false
        return runCatching {
            val clip = ClipData.newPlainText(CLIP_LABEL, text).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
            }
            cm.setPrimaryClip(clip)
            true
        }.onFailure { Timber.w(it, "setPrimaryClip failed") }
            .getOrDefault(false)
    }

    override fun currentText(): String? {
        val cm = clipboard ?: return null
        return runCatching { cm.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
    }

    override fun restore(snapshot: ClipSnapshot) {
        val cm = clipboard ?: return
        when (snapshot) {
            is ClipSnapshot.Value -> runCatching { cm.setPrimaryClip(snapshot.clip) }
                .onFailure { Timber.w(it, "restore clipboard failed") }

            ClipSnapshot.Empty -> runCatching { cm.clearPrimaryClip() }
                .onFailure { Timber.w(it, "clearPrimaryClip failed") }

            ClipSnapshot.Unreadable -> Unit
        }
    }

    private companion object {
        const val CLIP_LABEL = "maa_vd_input"
    }
}

internal class ServicePortRemoteInput(
    private val servicePort: PrivilegedServicePort,
) : RemoteInputPort {
    override suspend fun injectText(text: String): Int {
        val service = servicePort.serviceOrNull() ?: return TextInjectResult.REJECTED
        return runCatching { service.injectText(text) }
            .onFailure { Timber.w(it, "injectText failed") }
            .getOrDefault(TextInjectResult.FAILED)
    }

    override suspend fun sendKey(keyCode: Int, metaState: Int): Boolean {
        val service = servicePort.serviceOrNull() ?: return false
        return runCatching { service.sendKey(keyCode, metaState) }
            .onFailure { Timber.w(it, "sendKey($keyCode, $metaState) failed") }
            .getOrDefault(false)
    }
}

/**
 * 虚拟屏手动文本与按键控制器：
 * 可见 ASCII 走 KeyCharacterMap 逐键注入；中文等非 ASCII 通过互斥锁保护宿主剪贴板快照、
 * 注入 KEYCODE_PASTE 并在延迟窗口后无痕恢复原剪贴板内容。
 */
internal class VirtualDisplayInputController(
    private val scope: CoroutineScope,
    private val clipboard: ClipboardPort?,
    private val remote: RemoteInputPort,
    private val mainDispatcher: CoroutineDispatcher? = null,
    private val ioDispatcher: CoroutineDispatcher = MaaDispatchers.IO,
    private val pasteSettleMs: Long = PASTE_SETTLE_MS,
    private val clipboardRestoreDelayMs: Long = CLIPBOARD_RESTORE_DELAY_MS,
) {
    private val inputMutex = Mutex()
    private var restoreJob: Job? = null
    private var prePasteSnapshot: ClipSnapshot? = null
    private var lastPastedText: String? = null

    // settle 完成前不还原，防游戏粘进原剪贴板
    private var pasteSettled = false

    private suspend inline fun <T> onMain(crossinline block: () -> T): T {
        val dispatcher = mainDispatcher
        return if (dispatcher != null) withContext(dispatcher) { block() } else block()
    }

    fun sendText(
        text: String,
        onResult: (Boolean) -> Unit = {},
        onFailure: (PreviewInputFailure) -> Unit = {},
    ) {
        if (text.isEmpty()) return
        scope.launch {
            var failure: PreviewInputFailure? = null
            val sent = inputMutex.withLock {
                when (withContext(ioDispatcher) { remote.injectText(text) }) {
                    TextInjectResult.OK -> true

                    TextInjectResult.UNMAPPABLE -> {
                        val (ok, pasteFailure) = pasteViaHostClipboard(text)
                        failure = pasteFailure
                        ok
                    }

                    TextInjectResult.PASTE_UNSUPPORTED -> {
                        Timber.w("sendText paste unsupported")
                        failure = PreviewInputFailure.PASTE_UNSUPPORTED
                        false
                    }

                    TextInjectResult.REJECTED -> {
                        Timber.w("sendText rejected by remote")
                        failure = PreviewInputFailure.SEND_FAILED
                        false
                    }

                    else -> {
                        Timber.w("sendText failed")
                        failure = PreviewInputFailure.SEND_FAILED
                        false
                    }
                }
            }
            onMain {
                failure?.let(onFailure)
                onResult(sent)
            }
        }
    }

    fun sendKey(
        keyCode: Int,
        onFailure: (PreviewInputFailure) -> Unit = {},
    ) {
        scope.launch {
            val ok = inputMutex.withLock {
                withContext(ioDispatcher) { remote.sendKey(keyCode, 0) }
            }
            if (!ok) {
                onMain { onFailure(PreviewInputFailure.SEND_FAILED) }
            }
        }
    }

    fun clear() {
        val cleanup = {
            restoreJob?.cancel()
            restoreJob = null
            val expected = lastPastedText
            if (pasteSettled && expected != null) {
                restoreIfUnchanged(expected)
            } else {
                resetPasteState()
            }
        }
        if (mainDispatcher != null) {
            scope.launch(mainDispatcher) { cleanup() }
        } else {
            cleanup()
        }
    }

    private suspend fun pasteViaHostClipboard(text: String): Pair<Boolean, PreviewInputFailure?> {
        val clipPort = clipboard ?: return false to PreviewInputFailure.PASTE_UNSUPPORTED
        val capturedNow = prePasteSnapshot == null
        val okToSet = onMain {
            if (capturedNow) {
                prePasteSnapshot = clipPort.snapshot()
            }
            val written = clipPort.setText(text)
            if (!written) {
                if (capturedNow) {
                    prePasteSnapshot = null
                } else if (restoreJob?.isActive != true) {
                    lastPastedText?.let(::scheduleRestore)
                }
            }
            written
        }
        if (!okToSet) {
            return false to PreviewInputFailure.SEND_FAILED
        }
        onMain {
            restoreJob?.cancel()
            restoreJob = null
            lastPastedText = text
            pasteSettled = false
        }

        val pasted = withContext(ioDispatcher) { remote.sendKey(KeyEvent.KEYCODE_PASTE, 0) }
        if (!pasted) {
            Timber.w("pasteViaHostClipboard: KEYCODE_PASTE failed")
        }

        // 持锁等目标消费粘贴（WAIT_FOR_FINISH 超时也可能已送达）
        delay(pasteSettleMs)
        onMain {
            pasteSettled = true
            scheduleRestore(text)
        }
        return pasted to if (pasted) null else PreviewInputFailure.SEND_FAILED
    }

    private fun scheduleRestore(expectedText: String) {
        restoreJob?.cancel()
        restoreJob = scope.launch {
            delay(clipboardRestoreDelayMs)
            onMain {
                restoreIfUnchanged(expectedText)
                restoreJob = null
            }
        }
    }

    private fun restoreIfUnchanged(expectedText: String) {
        val clipPort = clipboard ?: return resetPasteState()
        val snapshot = prePasteSnapshot ?: return resetPasteState()
        resetPasteState()
        // 后台读剪贴板返回 null 时仍还原
        val current = clipPort.currentText()
        if (current == null || current == expectedText) {
            clipPort.restore(snapshot)
        }
    }

    private fun resetPasteState() {
        prePasteSnapshot = null
        lastPastedText = null
        pasteSettled = false
    }

    private companion object {
        const val PASTE_SETTLE_MS = 150L
        const val CLIPBOARD_RESTORE_DELAY_MS = 300L
    }
}
