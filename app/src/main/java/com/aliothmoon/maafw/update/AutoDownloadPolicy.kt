package com.aliothmoon.maafw.update

import android.content.Context
import android.net.ConnectivityManager
import androidx.annotation.StringRes
import com.aliothmoon.maafw.R
import timber.log.Timber
import java.util.Locale

/** 启动检测到更新后的自动下载策略 */
enum class AutoDownloadPolicy(@param:StringRes val labelRes: Int) {
    OFF(R.string.settings_auto_download_off),
    WIFI_ONLY(R.string.settings_auto_download_wifi_only),
    ALWAYS(R.string.settings_auto_download_always);

    fun allowsAutoDownload(isUnmetered: () -> Boolean): Boolean = when (this) {
        OFF -> false
        WIFI_ONLY -> isUnmetered()
        ALWAYS -> true
    }

    companion object {
        /** 兼容旧版布尔值（true/false）与枚举名 */
        fun fromStored(raw: String): AutoDownloadPolicy = when (raw.trim().uppercase(Locale.ROOT)) {
            "WIFI_ONLY" -> WIFI_ONLY
            "ALWAYS", "TRUE" -> ALWAYS
            "OFF", "FALSE", "" -> OFF
            else -> OFF
        }
    }
}

/** 基于系统计费状态判定当前是否处于非计费网络；读不到按计费网络处理 */
fun isActiveNetworkUnmetered(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return runCatching { !cm.isActiveNetworkMetered }
        .onFailure { Timber.w(it, "Failed to read active network metered state; treating as metered") }
        .getOrDefault(false)
}
