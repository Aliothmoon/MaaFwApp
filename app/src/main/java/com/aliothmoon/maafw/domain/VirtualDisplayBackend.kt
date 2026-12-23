package com.aliothmoon.maafw.domain

import com.aliothmoon.maafw.constant.VirtualDisplayBackendMode

/** 后台模式虚拟屏建屏方式：Legacy 走 DisplayManager，VDM（Android 14+）走 VirtualDevice 独立显示组 */
enum class VirtualDisplayBackend(val aidlMode: Int) {
    LEGACY(VirtualDisplayBackendMode.LEGACY),
    VDM(VirtualDisplayBackendMode.VDM),
    ;

    companion object {
        fun resolve(raw: String): VirtualDisplayBackend =
            runCatching { valueOf(raw) }.getOrDefault(LEGACY)
    }
}
