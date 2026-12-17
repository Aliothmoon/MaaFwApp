package com.aliothmoon.maafw.overlay.screensaver

import com.aliothmoon.maafw.runner.RunScreenSaver
import com.aliothmoon.maafw.runner.ScreenSaverShow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 多屏共用同一层屏保遮罩
 *
 * 遮罩是窗口级的，整个 app 只有一份：第一块屏 show 盖上，第二块屏 show 只会拿到
 * ALREADY_SHOWN。各自登记一次、收工各减一次，最后一块屏结束时才真正撤——
 * 否则 A 屏跑完就把 B 屏还盖着的屏保一起撤了
 */
class RefCountScreenSaver(private val delegate: RunScreenSaver) : RunScreenSaver {

    private val mutex = Mutex()
    private var holders = 0
    private var visible = false

    override suspend fun show(): ScreenSaverShow = mutex.withLock {
        holders += 1
        if (holders > 1) {
            // 已经盖着：这一路也算「自己盖上了」，收工时才会配平这次 hide
            return@withLock ScreenSaverShow.SHOWN
        }
        when (val result = delegate.show()) {
            ScreenSaverShow.SHOWN -> {
                visible = true
                ScreenSaverShow.SHOWN
            }
            ScreenSaverShow.ALREADY_SHOWN -> {
                // 用户自己手动盖的那份不归这一轮管，收工也不撤
                visible = false
                ScreenSaverShow.ALREADY_SHOWN
            }
            ScreenSaverShow.FAILED -> {
                holders -= 1
                ScreenSaverShow.FAILED
            }
        }
    }

    override suspend fun hide() = mutex.withLock {
        if (holders > 0) holders -= 1
        if (holders == 0 && visible) {
            visible = false
            delegate.hide()
        }
    }
}
