package com.aliothmoon.maafw.di

import android.content.Context
import android.os.Process
import com.aliothmoon.maafw.BuildConfig
import com.aliothmoon.maafw.MaaDispatchers
import com.aliothmoon.maafw.config.UserConfigurationStore
import com.aliothmoon.maafw.config.passwordPlaintexts
import com.aliothmoon.maafw.constant.AppFiles
import com.aliothmoon.maafw.constant.AppPaths
import com.aliothmoon.maafw.log.AppLogWriter
import com.aliothmoon.maafw.log.DeviceInfoCollector
import com.aliothmoon.maafw.log.DeviceInfoText
import com.aliothmoon.maafw.log.LogCatalog
import com.aliothmoon.maafw.log.LogExportCollector
import com.aliothmoon.maafw.log.LogExportService
import com.aliothmoon.maafw.log.PrivilegedDeathForensics
import com.aliothmoon.maafw.log.ProcessExitRecorder
import com.aliothmoon.maafw.log.ProcessForensics
import com.aliothmoon.maafw.privileged.PrivilegedServicePort
import com.aliothmoon.maafw.privileged.RemoteServiceManager
import com.aliothmoon.maafw.project.PiUnpackDiagnostics
import com.aliothmoon.maafw.remote.RemoteRuntimePaths
import com.aliothmoon.maafw.root.ScheduleWakePlan
import com.aliothmoon.maafw.root.userIdOf
import com.aliothmoon.maafw.settings.AppSettingsManager
import com.aliothmoon.maafw.settings.LabSettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import timber.log.Timber
import java.io.File

private const val REMOTE_EXTRA_TIMEOUT_MS = 5_000L
private const val RUNTIME_LOG_TAIL_BYTES = 65_536

val logModule = module {
    single { AppLogWriter(isDebugMode = get<AppSettingsManager>().debugMode::value) }
    single { ProcessExitRecorder(androidContext(), get<PrivilegedServicePort>()) }
    single {
        ProcessForensics(
            servicePort = get(),
            recorder = get(),
            forensics = PrivilegedDeathForensics(PrivilegedDeathForensics.PrefsStore(androidContext())),
            dir = { File(AppPaths.LOG_DIR, AppFiles.PRIVILEGED_DEATH_DIR) },
            processPrefix = "${BuildConfig.APPLICATION_ID}:",
        )
    }
    single {
        val context = androidContext()
        val configurationStore = get<UserConfigurationStore>()
        val servicePort = get<PrivilegedServicePort>()
        val remoteExtraScope = CoroutineScope(SupervisorJob() + MaaDispatchers.IO)
        LogExportService(
            context = context,
            baseDir = { AppPaths.ROOT },
            roots = { listOf(AppPaths.LOG_DIR, AppPaths.DEBUG_DIR) },
            piLogs = {
                LogExportCollector.PiLogs(File(AppPaths.ROOT, AppFiles.PI_DIR), BuildConfig.MAFW_PI_LOG_INCLUDE.toList())
            },
            debugMode = get<AppSettingsManager>().debugMode::value,
            deviceInfo = {
                DeviceInfoText.render(
                    DeviceInfoCollector.collect(
                        context = context,
                        storageDir = AppPaths.ROOT,
                        labFlags = get<LabSettingsManager>().formatForDiagnostics(),
                    ),
                )
            },
            secrets = { configurationStore.data.first().passwordPlaintexts() },
            flushAppLog = { get<AppLogWriter>().flush() },
            piUnpackDiagnostics = { get<PiUnpackDiagnostics>().readReport() },
            remoteExtras = { collectRemoteExtras(context, servicePort, remoteExtraScope) },
        )
    }
}

private suspend fun collectRemoteExtras(
    context: Context,
    servicePort: PrivilegedServicePort,
    scope: CoroutineScope,
): LogExportService.RemoteExportExtras {
    val srv = servicePort.serviceOrNull()
    val runtimeDeferred = scope.async {
        val runtimeLogs = LinkedHashMap<String, String>()
        if (srv != null) {
            val names = RemoteRuntimePaths.RUNTIME_LOG_NAMES +
                LogCatalog.REMOTE.slotNames() +
                ScheduleWakePlan.logFileNames(userIdOf(Process.myUid()))
            for (fileName in names) {
                val tail = runCatching { srv.readRuntimeLogTail(fileName, RUNTIME_LOG_TAIL_BYTES) }.getOrDefault("")
                if (tail.isNotEmpty()) runtimeLogs[fileName] = tail
            }
        } else {
            RemoteServiceManager.readActiveLaunchLogTailFallback(RUNTIME_LOG_TAIL_BYTES)?.let { (fileName, tail) ->
                if (tail.isNotEmpty()) runtimeLogs[fileName] = tail
            }
        }
        runtimeLogs
    }
    val avcDeferred = if (srv != null) {
        scope.async {
            val remotePid = runCatching { srv.pid() }.getOrDefault(0)
            val myPid = runCatching { Process.myPid() }.getOrDefault(0)
            val pids = intArrayOf(myPid, remotePid).filter { it > 0 }.toIntArray()
            runCatching { srv.dumpAvcDenied(context.packageName, pids) }.getOrDefault("")
        }
    } else {
        null
    }
    val runtimeLogs = withTimeoutOrNull(REMOTE_EXTRA_TIMEOUT_MS) { runtimeDeferred.await() } ?: run {
        Timber.w("collect runtime logs timed out after %dms", REMOTE_EXTRA_TIMEOUT_MS)
        emptyMap()
    }
    val avcDenied = if (avcDeferred != null) {
        withTimeoutOrNull(REMOTE_EXTRA_TIMEOUT_MS) { avcDeferred.await() } ?: run {
            Timber.w("collect avc snapshot timed out after %dms", REMOTE_EXTRA_TIMEOUT_MS)
            ""
        }
    } else {
        ""
    }
    return LogExportService.RemoteExportExtras(runtimeLogs = runtimeLogs, avcDenied = avcDenied)
}
