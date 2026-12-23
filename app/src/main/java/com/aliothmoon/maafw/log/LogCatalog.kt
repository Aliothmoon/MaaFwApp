package com.aliothmoon.maafw.log

import com.aliothmoon.maafw.constant.AppFiles

/**
 * 日志与诊断产物的目录/文件名集中登记
 *
 * 导出筛选、应用日志轮转、框架备份保留、运行会话日志、定时触发日志与解包诊断都从这里取名，
 * 避免各处各自硬编码同一份路径而漂移
 */
object LogCatalog {

    // 以下位于 <external>/log/ 根下
    const val APP_LOG = "app.log"
    const val MAAFW_LOG = "maafw.log"
    const val SCHEDULE_TRIGGER_LOG = "schedule-trigger.log"

    /** `app.log` 与 `app.<n>.log`；与 [appLogRotated] 是一对 */
    val APP_LOG_PATTERN = Regex("""app(\.\d+)?\.log""")

    fun appLogRotated(index: Int): String = "app.$index.log"

    // 以下为 <external>/log/ 或 <external>/debug/ 下的子目录名
    const val RUN_DIR = "run"
    const val FOCUS_DIR = AppFiles.FOCUS_DIR
    const val MANUAL_DIR = AppFiles.MANUAL_SCREENSHOT_DIR
    const val CRASH_DIR = AppFiles.CRASH_DIR
    const val PRIVILEGED_DEATH_DIR = AppFiles.PRIVILEGED_DEATH_DIR
    const val LOGCAT_DIR = AppFiles.LOGCAT_DIR
    const val ON_ERROR_DIR = "on_error"
    const val EXPORT_DIR = "export"

    // 导出 zip 根级附加条目
    const val PROPERTIES_ENTRY = "properties.txt"
    const val DEVICE_INFO_ENTRY = "device_info.txt"
    const val SKIPPED_ENTRY = "export_skipped.txt"

    /** 非归档 PI 解包失败诊断，落内部 filesDir 并在日志导出时随 zip 带出 */
    const val PI_UNPACK_DIAG_ENTRY = "pi_unpack_diag.txt"

    /**
     * 按次或按轮堆文件的目录；导出只带近 [LogExportCollector.ROLLING_KEEP_DAYS] 天
     *
     * 加新滚动目录时同步往这里补一条，否则一年后的导出包会有上千个文件
     */
    val ROLLING_DIRS = listOf(
        RUN_DIR,
        FOCUS_DIR,
        MANUAL_DIR,
        LOGCAT_DIR,
        CRASH_DIR,
        PRIVILEGED_DEATH_DIR,
        ON_ERROR_DIR,
    )
}
