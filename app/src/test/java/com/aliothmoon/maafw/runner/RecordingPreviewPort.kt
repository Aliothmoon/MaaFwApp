package com.aliothmoon.maafw.runner

import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 只记调用次数：Surface 是平台类型，JVM 单测里不构造也不解引用 */
class RecordingPreviewPort : PreviewPort {
    override val markers: StateFlow<List<PreviewTouchMarker>> = MutableStateFlow(emptyList())
    override val surfaceEpoch: StateFlow<Int> = MutableStateFlow(0)

    var attachCount: Int = 0
        private set
    var detachCount: Int = 0
        private set

    override fun attachSurface(surface: Surface) {
        attachCount++
    }

    override fun detachSurface() {
        detachCount++
    }

    /** 预览上的手动触摸，按调用顺序记 */
    data class Touch(val x: Int, val y: Int, val action: String, val contact: Int)

    val touches = mutableListOf<Touch>()
    val sentTexts = mutableListOf<String>()
    val sentKeys = mutableListOf<Int>()
    var clearedInputCount: Int = 0
        private set

    override fun touchDown(x: Int, y: Int, contact: Int) {
        touches += Touch(x, y, "down", contact)
    }

    override fun touchMove(x: Int, y: Int, contact: Int) {
        touches += Touch(x, y, "move", contact)
    }

    override fun touchUp(x: Int, y: Int, contact: Int) {
        touches += Touch(x, y, "up", contact)
    }

    override fun sendText(
        text: String,
        onResult: (Boolean) -> Unit,
        onFailure: (PreviewInputFailure) -> Unit,
    ) {
        sentTexts += text
        onResult(true)
    }

    override fun sendKey(keyCode: Int, onFailure: (PreviewInputFailure) -> Unit) {
        sentKeys += keyCode
    }

    override fun clearPendingInput() {
        clearedInputCount++
    }
}
